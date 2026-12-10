package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.core.AgentInterceptor.ToolCall;

/**
 * Package-private cohesive tool batch scheduler handling argument preparation & validation,
 * interceptor chain, serialized event delivery across sequential and parallel virtual-thread modes,
 * nested {@code ctx.callTool} dispatch, and deterministic settlement.
 */
record ToolBatch(
        List<AgentInterceptor> interceptors,
        String sessionId,
        int turn,
        Map<String, AgentTool<?>> declaredTools,
        Map<String, AgentTool<?>> callableTools,
        CancellationToken cancel,
        SignalBus bus,
        Consumer<AgentEvent> emit) {

    private static final int MAX_NESTING_DEPTH = 16;

    record Batch(Usage usage, boolean terminated, JiException terminalError, int eagerHits) {}

    record Entry(Message.ToolResult msg, ToolResult result, Usage usage, long durationMs, JiException terminalError) {}

    private record IndexedEntry(int index, Content.ToolCall call, Entry entry) {}

    /**
     * Thread-safe event buffer used by eager streaming tool dispatch: queues progress/nested
     * events emitted during model decoding and flushes them in exact order once {@link ToolBatch}
     * attaches the live sink after {@link AgentEvent.MessageEnd}.
     */
    private static final class BufferedEventSink implements Consumer<AgentEvent> {
        private final ReentrantLock lock = new ReentrantLock();
        private final List<AgentEvent> queued = new ArrayList<>();
        private Consumer<AgentEvent> live;

        @Override
        public void accept(AgentEvent event) {
            Consumer<AgentEvent> target;
            lock.lock();
            try {
                target = live;
                if (target == null) {
                    queued.add(event);
                    return;
                }
            } finally {
                lock.unlock();
            }
            target.accept(event);
        }

        void attach(Consumer<AgentEvent> sink) {
            List<AgentEvent> backlog;
            lock.lock();
            try {
                live = sink;
                backlog = queued.isEmpty() ? List.of() : List.copyOf(queued);
                queued.clear();
            } finally {
                lock.unlock();
            }
            for (AgentEvent ev : backlog) sink.accept(ev);
        }
    }

    private record Preflight(BufferedEventSink sink, CompletableFuture<Entry> future) {
        Entry await(Content.ToolCall call, CancellationToken cancel) {
            try {
                return future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel.cancel();
                return skippedEntry(call, "Skipped due to cancellation.", 0, null);
            } catch (Exception e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof VirtualMachineError vme) throw vme;
                if (cause instanceof JiException ji && isTerminal(ji)) {
                    return skippedEntry(call, terminalReason(ji), 0, ji);
                }
                return skippedEntry(call, messageOf(cause), 0, null);
            }
        }
    }

    /**
     * Speculatively starts strictly {@code readOnly && idempotent} (non-{@code SEQUENTIAL}) tools
     * as soon as their {@link io.github.bubbletea007.ji.ai.AssistantEvent.ToolCallEnd} seals during
     * model streaming, enforcing a read-after-write barrier once any mutating/sequential call appears.
     */
    static final class EagerDispatcher implements AutoCloseable {
        private final ToolBatch workerBatch;
        private final CancellationToken eagerCancel;
        private final String parentId;
        private final Map<String, Preflight> preflights = new ConcurrentHashMap<>();
        private volatile boolean barrierClosed;

        EagerDispatcher(
                List<AgentInterceptor> interceptors,
                String sessionId,
                int turn,
                Map<String, AgentTool<?>> declared,
                Map<String, AgentTool<?>> callable,
                CancellationToken parentCancel,
                SignalBus bus,
                String parentId) {
            this.eagerCancel = CancellationToken.linked(parentCancel);
            this.parentId = parentId;
            this.workerBatch = new ToolBatch(
                    interceptors, sessionId, turn, declared, callable, eagerCancel, bus, AgentEvent.Listener.NONE);
        }

        void onToolCallEnd(Content.ToolCall call) {
            if (barrierClosed || eagerCancel.isCancelled() || call == null) return;
            AgentTool<?> tool = workerBatch.declaredTools.get(call.name());
            if (tool == null
                    || tool.metadata().exposure() == AgentTool.Exposure.HIDDEN
                    || tool.executionMode() == ToolExecutionMode.SEQUENTIAL
                    || !tool.metadata().annotations().readOnly()
                    || !tool.metadata().annotations().idempotent()) {
                // Read-after-write barrier: do not overlap subsequent reads ahead of a mutating/sequential call.
                barrierClosed = true;
                return;
            }
            BufferedEventSink sink = new BufferedEventSink();
            CompletableFuture<Entry> future = new CompletableFuture<>();
            Preflight preflight = new Preflight(sink, future);
            if (preflights.putIfAbsent(call.id(), preflight) != null) return;
            Thread.ofVirtual().name("ji-eager-tool-" + call.name()).start(() -> {
                try {
                    future.complete(workerBatch.executeTimed(call, workerBatch.declaredTools, parentId, sink, 0));
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        }

        Preflight take(String toolCallId) {
            return toolCallId == null ? null : preflights.remove(toolCallId);
        }

        void discardAll() {
            barrierClosed = true;
            eagerCancel.cancel();
            preflights.clear();
            eagerCancel.close();
        }

        @Override
        public void close() {
            if (!preflights.isEmpty()) eagerCancel.cancel();
            preflights.clear();
            eagerCancel.close();
        }
    }

    Batch run(
            ToolExecutionMode mode,
            List<Content.ToolCall> calls,
            String parentId,
            EagerDispatcher eager,
            Consumer<Entry> onResult) {
        if (mode == ToolExecutionMode.SEQUENTIAL || calls.size() <= 1) {
            return runSequential(calls, parentId, eager, onResult);
        }
        // Segmented barrier scheduling: consecutive parallel-safe calls execute concurrently on
        // virtual threads, while any SEQUENTIAL tool acts as an ordered barrier instead of
        // degrading the entire batch to sequential execution.
        Usage usage = Usage.ZERO;
        int eagerHits = 0;
        boolean allTerminating = !calls.isEmpty();
        int i = 0;
        while (i < calls.size()) {
            boolean isBarrier = isSequentialTool(calls.get(i));
            int end = i + 1;
            if (!isBarrier) {
                while (end < calls.size() && !isSequentialTool(calls.get(end))) end++;
            }
            List<Content.ToolCall> segment = calls.subList(i, end);
            Batch seg = segment.size() == 1
                    ? runSequential(segment, parentId, eager, onResult)
                    : runParallel(segment, parentId, eager, onResult);
            usage = usage.plus(seg.usage());
            eagerHits += seg.eagerHits();
            if (seg.terminalError() != null || seg.terminated()) {
                if (end < calls.size()) {
                    String skipReason = seg.terminalError() != null
                            ? terminalReason(seg.terminalError())
                            : "Skipped after terminating tool result.";
                    for (int j = end; j < calls.size(); j++) {
                        Content.ToolCall rest = calls.get(j);
                        emit.accept(new AgentEvent.ToolExecutionStart(rest, parentId));
                        Entry sk = skippedEntry(rest, skipReason, 0, null);
                        emit.accept(new AgentEvent.ToolExecutionEnd(rest, sk.result(), 0, parentId));
                        onResult.accept(sk);
                    }
                }
                return new Batch(
                        usage, seg.terminalError() == null && seg.terminated(), seg.terminalError(), eagerHits);
            }
            allTerminating = false;
            i = end;
        }
        return new Batch(usage, allTerminating, null, eagerHits);
    }

    private boolean isSequentialTool(Content.ToolCall call) {
        AgentTool<?> tool = declaredTools.get(call.name());
        return tool != null && tool.executionMode() == ToolExecutionMode.SEQUENTIAL;
    }

    private Batch runSequential(
            List<Content.ToolCall> calls, String parentId, EagerDispatcher eager, Consumer<Entry> onResult) {
        Usage usage = Usage.ZERO;
        int eagerHits = 0;
        boolean allTerminating = !calls.isEmpty();
        boolean hardTerminated = false;
        for (int i = 0; i < calls.size(); i++) {
            Content.ToolCall c = calls.get(i);
            emit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
            Preflight preflight = eager != null ? eager.take(c.id()) : null;
            Entry e;
            if (preflight != null) {
                eagerHits++;
                preflight.sink().attach(emit);
                e = preflight.await(c, cancel);
            } else {
                e = executeTimed(c, declaredTools, parentId, emit, 0);
            }
            emit.accept(new AgentEvent.ToolExecutionEnd(c, e.result(), e.durationMs(), parentId));
            onResult.accept(e);
            usage = usage.plus(e.usage());
            if (e.terminalError() != null || (e.result().isError() && e.result().terminating())) {
                String skipReason = e.terminalError() != null
                        ? terminalReason(e.terminalError())
                        : "Skipped after terminating denial.";
                for (int j = i + 1; j < calls.size(); j++) {
                    Content.ToolCall rest = calls.get(j);
                    emit.accept(new AgentEvent.ToolExecutionStart(rest, parentId));
                    Entry sk = skippedEntry(rest, skipReason, 0, null);
                    emit.accept(new AgentEvent.ToolExecutionEnd(rest, sk.result(), 0, parentId));
                    onResult.accept(sk);
                }
                return new Batch(usage, e.terminalError() == null, e.terminalError(), eagerHits);
            }
            if (!e.result().terminating()) allTerminating = false;
        }
        return new Batch(usage, allTerminating || hardTerminated, null, eagerHits);
    }

    private Batch runParallel(
            List<Content.ToolCall> calls, String parentId, EagerDispatcher eager, Consumer<Entry> onResult) {
        Entry[] ordered = new Entry[calls.size()];
        ReentrantLock emitLock = new ReentrantLock();
        Consumer<AgentEvent> serialEmit = event -> {
            emitLock.lock();
            try {
                emit.accept(event);
            } finally {
                emitLock.unlock();
            }
        };
        int submitted = 0;
        int eagerHits = 0;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var completion = new ExecutorCompletionService<IndexedEntry>(exec);
            for (int i = 0; i < calls.size(); i++) {
                Content.ToolCall c = calls.get(i);
                serialEmit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
                Preflight preflight = eager != null ? eager.take(c.id()) : null;
                if (preflight != null) {
                    eagerHits++;
                    preflight.sink().attach(serialEmit);
                }
                int idx = i;
                submitted++;
                completion.submit(() -> {
                    Entry e = preflight != null
                            ? preflight.await(c, cancel)
                            : executeTimed(c, declaredTools, parentId, serialEmit, 0);
                    if (e.terminalError() != null) cancel.cancel();
                    return new IndexedEntry(idx, c, e);
                });
            }
            for (int done = 0; done < submitted; done++) {
                try {
                    IndexedEntry finished = completion.take().get();
                    Entry e = finished.entry();
                    serialEmit.accept(
                            new AgentEvent.ToolExecutionEnd(finished.call(), e.result(), e.durationMs(), parentId));
                    ordered[finished.index()] = e;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    cancel.cancel();
                    break;
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    if (cause instanceof VirtualMachineError vme) throw vme;
                    if (cause instanceof JiException ji && isTerminal(ji)) cancel.cancel();
                }
            }
        }
        Usage usage = Usage.ZERO;
        JiException terminalError = null;
        boolean allTerminating = !calls.isEmpty();
        boolean hardTerminated = false;
        for (int k = 0; k < calls.size(); k++) {
            if (ordered[k] == null) {
                Content.ToolCall c = calls.get(k);
                ordered[k] = skippedEntry(c, "Skipped due to cancellation.", 0, null);
                serialEmit.accept(new AgentEvent.ToolExecutionEnd(c, ordered[k].result(), 0, parentId));
            }
            Entry e = ordered[k];
            onResult.accept(e);
            usage = usage.plus(e.usage());
            if (e.terminalError() != null) {
                if (terminalError == null) terminalError = e.terminalError();
                allTerminating = false;
            } else {
                if (e.result().isError() && e.result().terminating()) hardTerminated = true;
                if (!e.result().terminating()) allTerminating = false;
            }
        }
        return new Batch(usage, (allTerminating || hardTerminated) && terminalError == null, terminalError, eagerHits);
    }

    @SuppressWarnings("unchecked")
    private <I> Entry executeTimed(
            Content.ToolCall call,
            Map<String, AgentTool<?>> scope,
            String parentId,
            Consumer<AgentEvent> sink,
            int depth) {
        if (cancel.isCancelled()) return skippedEntry(call, "Skipped due to cancellation.", 0, null);
        long t0 = System.nanoTime();
        AtomicReference<Usage> nestedUsage = new AtomicReference<>(Usage.ZERO);
        try {
            AgentTool<I> tool = (AgentTool<I>) scope.get(call.name());
            if (tool == null || tool.metadata().exposure() == AgentTool.Exposure.HIDDEN) {
                return entryOf(call, ToolResult.error(unknownToolMessage(call.name(), scope)), Usage.ZERO, t0);
            }
            cancel.throwIfCancelled();
            Map<String, Object> validated =
                    tool.parameters().validateToolArguments(tool.name(), tool.prepareArguments(call.arguments()));
            ToolCall initial = new ToolCall(sessionId, turn, parentId, call, tool, validated, cancel);
            ToolResult res = Run.buildChain(
                            interceptors,
                            AgentInterceptor::interceptTool,
                            tc -> invokeTool(tool, tc, initial.arguments(), call, parentId, sink, depth, nestedUsage))
                    .proceed(initial);
            ToolResult effective = res == null ? ToolResult.text("") : res;
            Usage total = nestedUsage.get().plus(effective.usage());
            return entryOf(call, effective, total, t0);
        } catch (JiException err) {
            long ms = elapsedMs(t0);
            return isTerminal(err)
                    ? skippedEntry(call, terminalReason(err), ms, err)
                    : skippedEntry(call, messageOf(err), ms, null);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable err) {
            return skippedEntry(call, messageOf(err), elapsedMs(t0), null);
        }
    }

    private <I> ToolResult invokeTool(
            AgentTool<I> tool,
            ToolCall tc,
            Map<String, Object> validatedInitialArgs,
            Content.ToolCall call,
            String parentId,
            Consumer<AgentEvent> sink,
            int depth,
            AtomicReference<Usage> nestedUsage) {
        AtomicBoolean progressOpen = new AtomicBoolean(true);
        try {
            cancel.throwIfCancelled();
            Map<String, Object> args = tc.arguments() == validatedInitialArgs
                    ? validatedInitialArgs
                    : tool.parameters().validateToolArguments(tool.name(), tc.arguments());
            AtomicInteger nestedSeq = new AtomicInteger();
            AgentTool.ToolCaller nestedCaller = (nestedName, nestedArgs) -> {
                if (depth >= MAX_NESTING_DEPTH) {
                    return ToolResult.error("Nested tool call depth exceeded (" + MAX_NESTING_DEPTH + ")");
                }
                Content.ToolCall nestedCall =
                        Content.toolCall(call.id() + "/" + nestedSeq.incrementAndGet(), nestedName, nestedArgs);
                sink.accept(new AgentEvent.ToolExecutionStart(nestedCall, call.id()));
                AgentTool<?> target = callableTools.get(nestedName);
                if (target == null || !target.metadata().exposure().isNestedCallable()) {
                    ToolResult denied = ToolResult.error(
                            target == null
                                    ? "Unknown tool: " + nestedName
                                    : "Tool \"" + nestedName + "\" is not callable from nested tools");
                    sink.accept(new AgentEvent.ToolExecutionEnd(nestedCall, denied, 0, call.id()));
                    return denied;
                }
                Entry e = executeTimed(nestedCall, callableTools, call.id(), sink, depth + 1);
                sink.accept(new AgentEvent.ToolExecutionEnd(nestedCall, e.result(), e.durationMs(), call.id()));
                nestedUsage.accumulateAndGet(e.usage(), Usage::plus);
                if (e.terminalError() != null) throw e.terminalError();
                return e.result();
            };
            var ctx = new AgentTool.Context(
                    sessionId,
                    call.id(),
                    parentId,
                    call.name(),
                    cancel,
                    bus,
                    u -> {
                        if (progressOpen.get()) sink.accept(new AgentEvent.ToolExecutionProgress(call, u, parentId));
                    },
                    nestedCaller);
            ToolResult r = tool.execute(tool.decodeInput(args), ctx);
            return r == null ? ToolResult.text("") : r;
        } catch (JiException e) {
            if (isTerminal(e)) throw e;
            return ToolResult.error(messageOf(e));
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable e) {
            return ToolResult.error(messageOf(e));
        } finally {
            progressOpen.set(false);
        }
    }

    private static Entry entryOf(Content.ToolCall c, ToolResult r, Usage usage, long t0) {
        return new Entry(Message.toolResult(c.id(), c.name(), r.content(), r.isError()), r, usage, elapsedMs(t0), null);
    }

    private static Entry skippedEntry(Content.ToolCall c, String reason, long ms, JiException terminalError) {
        Message.ToolResult message = Message.toolResult(c.id(), c.name(), reason, true);
        return new Entry(
                message, new ToolResult(message.content(), true, false, null, null), Usage.ZERO, ms, terminalError);
    }

    private static long elapsedMs(long t0) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    }

    private static boolean isTerminal(JiException error) {
        return error.is(JiException.Code.ABORTED)
                || error.is(JiException.Code.TIMEOUT)
                || error.is(JiException.Code.GUARDRAIL);
    }

    private static String terminalReason(JiException error) {
        if (error.is(JiException.Code.TIMEOUT)) return "Operation timed out";
        if (error.is(JiException.Code.GUARDRAIL)) return messageOf(error);
        return "Operation aborted";
    }

    static String messageOf(Throwable t) {
        String m = t.getMessage();
        return m != null && !m.isBlank() ? m : t.getClass().getSimpleName();
    }

    private static String unknownToolMessage(String requested, Map<String, AgentTool<?>> scope) {
        String base = "Unknown tool: " + requested;
        if (requested == null || requested.isBlank() || scope == null || scope.isEmpty()) return base;
        String needle = requested.toLowerCase(java.util.Locale.ROOT);
        String best = null;
        int bestDist = Integer.MAX_VALUE;
        int maxDist = Math.max(2, needle.length() / 2);
        for (var e : scope.entrySet()) {
            AgentTool<?> candidate = e.getValue();
            if (candidate == null || candidate.metadata().exposure() == AgentTool.Exposure.HIDDEN) continue;
            String name = e.getKey();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            int d = lower.equals(needle) ? 0 : levenshtein(needle, lower);
            if (d < bestDist && d <= maxDist) {
                bestDist = d;
                best = name;
            }
        }
        return best != null ? base + ". Did you mean: \"" + best + "\"?" : base;
    }

    private static int levenshtein(String a, String b) {
        int m = a.length(), n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }
}
