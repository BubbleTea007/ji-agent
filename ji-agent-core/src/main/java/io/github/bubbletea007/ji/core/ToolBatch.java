package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.core.AgentInterceptor.ToolCall;

/**
 * Package-private cohesive tool batch scheduler handling argument preparation and validation,
 * interceptor chain, serialized event delivery across sequential and parallel virtual-thread modes,
 * nested {@code ctx.callTool} dispatch, native handoff detection, and deterministic settlement.
 */
record ToolBatch(
        List<AgentInterceptor> interceptors,
        String sessionId,
        int turn,
        Map<String, AgentTool<?>> declaredTools,
        Map<String, AgentTool<?>> callableTools,
        CancellationToken cancel,
        SignalBus bus,
        RunContext runContext,
        Consumer<AgentEvent> emit,
        Executor executor) {

    private static final int MAX_NESTING_DEPTH = 16;

    record Batch(Usage usage, boolean terminated, Handoff.Transfer handoff, JiException terminalError, int eagerHits) {}

    record Entry(Message.ToolResult msg, ToolResult result, Usage usage, long durationMs, JiException terminalError) {}

    private record IndexedEntry(int index, Content.ToolCall call, Entry entry) {}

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

    static final class EagerDispatcher implements AutoCloseable {
        private final ToolBatch workerBatch;
        private final CancellationToken eagerCancel;
        private final String parentId;
        private final Executor executor;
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
                RunContext runContext,
                String parentId,
                Executor executor) {
            this.eagerCancel = CancellationToken.linked(parentCancel);
            this.parentId = parentId;
            this.executor = executor == null ? Agent.DEFAULT_EXECUTOR : executor;
            this.workerBatch = new ToolBatch(
                    interceptors,
                    sessionId,
                    turn,
                    declared,
                    callable,
                    eagerCancel,
                    bus,
                    runContext,
                    AgentEvent.Listener.NONE,
                    this.executor);
        }

        void onToolCallEnd(Content.ToolCall call) {
            if (barrierClosed || eagerCancel.isCancelled() || call == null) return;
            AgentTool<?> tool = workerBatch.declaredTools.get(call.name());
            if (tool == null
                    || tool.metadata().exposure() == AgentTool.Exposure.HIDDEN
                    || tool.executionMode() == ToolExecutionMode.SEQUENTIAL
                    || !tool.metadata().executionPolicy().eagerEligible()) {
                barrierClosed = true;
                return;
            }
            BufferedEventSink sink = new BufferedEventSink();
            CompletableFuture<Entry> future = new CompletableFuture<>();
            Preflight preflight = new Preflight(sink, future);
            if (preflights.putIfAbsent(call.id(), preflight) != null) return;
            try {
                executor.execute(() -> {
                    try {
                        future.complete(workerBatch.executeTimed(call, workerBatch.declaredTools, parentId, sink, 0));
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                });
            } catch (RejectedExecutionException rejected) {
                // Eager dispatch is an optimization only: drop the preflight and let the main batch run it.
                preflights.remove(call.id(), preflight);
            }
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
                            : (seg.handoff() != null
                                    ? "Skipped after handoff transfer."
                                    : "Skipped after terminating tool result.");
                    skipRemaining(calls, end, skipReason, parentId, onResult);
                }
                return new Batch(
                        usage,
                        seg.terminalError() == null && seg.terminated(),
                        seg.handoff(),
                        seg.terminalError(),
                        eagerHits);
            }
            allTerminating = false;
            i = end;
        }
        return new Batch(usage, allTerminating, null, null, eagerHits);
    }

    private void skipRemaining(
            List<Content.ToolCall> calls, int fromIndex, String reason, String parentId, Consumer<Entry> onResult) {
        for (int j = fromIndex; j < calls.size(); j++) {
            Content.ToolCall rest = calls.get(j);
            emit.accept(new AgentEvent.ToolExecutionStart(rest, parentId));
            Entry sk = skippedEntry(rest, reason, 0, null);
            emit.accept(new AgentEvent.ToolExecutionEnd(rest, sk.result(), 0, parentId));
            onResult.accept(sk);
        }
    }

    private static final class Settlement {
        Usage usage = Usage.ZERO;
        JiException terminalError;
        Handoff.Transfer handoff;
        boolean allTerminating;
        boolean hardTerminated;

        Settlement(boolean nonEmpty) {
            this.allTerminating = nonEmpty;
        }

        void record(Entry e) {
            usage = usage.plus(e.usage());
            if (handoff == null) handoff = extractHandoff(e.result());
            if (e.terminalError() != null) {
                if (terminalError == null) terminalError = e.terminalError();
                allTerminating = false;
            } else {
                if (e.result().isError() && e.result().terminating()) hardTerminated = true;
                if (!e.result().terminating()) allTerminating = false;
            }
        }

        boolean shouldStop() {
            return terminalError != null || handoff != null || hardTerminated;
        }

        String skipReason() {
            if (terminalError != null) return terminalReason(terminalError);
            return handoff != null ? "Skipped after handoff transfer." : "Skipped after terminating denial.";
        }

        Batch finish(int eagerHits) {
            return new Batch(
                    usage,
                    (allTerminating || hardTerminated || handoff != null) && terminalError == null,
                    handoff,
                    terminalError,
                    eagerHits);
        }
    }

    private boolean isSequentialTool(Content.ToolCall call) {
        AgentTool<?> tool = declaredTools.get(call.name());
        if (tool == null) return false;
        if (tool.executionMode() == ToolExecutionMode.SEQUENTIAL) return true;
        return tool.executionMode() == null && tool.metadata().annotations().destructive();
    }

    private Batch runSequential(
            List<Content.ToolCall> calls, String parentId, EagerDispatcher eager, Consumer<Entry> onResult) {
        Settlement settlement = new Settlement(!calls.isEmpty());
        int eagerHits = 0;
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
            settlement.record(e);
            if (settlement.shouldStop()) {
                skipRemaining(calls, i + 1, settlement.skipReason(), parentId, onResult);
                return settlement.finish(eagerHits);
            }
        }
        return settlement.finish(eagerHits);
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
        Executor exec = executor == null ? Agent.DEFAULT_EXECUTOR : executor;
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
            try {
                completion.submit(() -> {
                    Entry e = preflight != null
                            ? preflight.await(c, cancel)
                            : executeTimed(c, declaredTools, parentId, serialEmit, 0);
                    if (e.terminalError() != null) cancel.cancel();
                    return new IndexedEntry(idx, c, e);
                });
                submitted++;
            } catch (RejectedExecutionException rejected) {
                Entry e;
                if (preflight != null) {
                    e = preflight.await(c, cancel);
                    if (e.terminalError() != null) cancel.cancel();
                } else {
                    e = skippedEntry(c, "Executor rejected tool task", 0, null);
                }
                serialEmit.accept(new AgentEvent.ToolExecutionEnd(c, e.result(), e.durationMs(), parentId));
                ordered[idx] = e;
            }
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
        Settlement settlement = new Settlement(!calls.isEmpty());
        for (int k = 0; k < calls.size(); k++) {
            if (ordered[k] == null) {
                Content.ToolCall c = calls.get(k);
                ordered[k] = skippedEntry(c, "Skipped due to cancellation.", 0, null);
                serialEmit.accept(new AgentEvent.ToolExecutionEnd(c, ordered[k].result(), 0, parentId));
            }
            Entry e = ordered[k];
            onResult.accept(e);
            settlement.record(e);
        }
        return settlement.finish(eagerHits);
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
            ToolCall initial = new ToolCall(sessionId, turn, parentId, call, tool, validated, cancel, runContext);
            ToolResult res = Chain.execute(
                    interceptors,
                    AgentInterceptor::interceptTool,
                    initial,
                    tc -> invokeTool(tool, tc, initial.arguments(), call, parentId, sink, depth, nestedUsage));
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
                    runContext,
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

    private static Handoff.Transfer extractHandoff(ToolResult result) {
        return result != null
                        && result.terminating()
                        && !result.isError()
                        && result.details() instanceof Handoff.Transfer t
                ? t
                : null;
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
