package io.github.bubbletea007.ji.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.core.AgentInterceptor.ToolCall;
import io.github.bubbletea007.ji.core.ToolResult.Effect;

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
        RunContext runContext,
        UsageReporter usageReporter,
        Consumer<Throwable> errorHandler,
        Consumer<AgentEvent> emit,
        Executor executor,
        Map<String, Approval.Decision> resumedDecisions,
        BooleanSupplier steeringPending) {

    ToolBatch {
        resumedDecisions = resumedDecisions == null ? Map.of() : Map.copyOf(resumedDecisions);
        steeringPending = steeringPending == null ? () -> false : steeringPending;
    }

    private static final int MAX_NESTING_DEPTH = 16;
    private static final String STEERING_SKIP_REASON = "Skipped due to queued user message.";

    record BatchResult(Usage usage, BatchOutcome outcome) {
        BatchResult {
            usage = usage == null ? Usage.ZERO : usage;
            outcome = Objects.requireNonNull(outcome, "outcome");
        }
    }

    sealed interface BatchOutcome
            permits BatchOutcome.Completed,
                    BatchOutcome.Suspended,
                    BatchOutcome.Terminated,
                    BatchOutcome.Handoff,
                    BatchOutcome.Failed {
        record Completed() implements BatchOutcome {}

        record Suspended(Map<String, String> metadata) implements BatchOutcome {
            public Suspended {
                metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
            }
        }

        record Terminated() implements BatchOutcome {}

        record Handoff(io.github.bubbletea007.ji.core.Handoff.Transfer transfer) implements BatchOutcome {
            public Handoff {
                Objects.requireNonNull(transfer, "transfer");
            }
        }

        record Failed(JiException terminalError) implements BatchOutcome {
            public Failed {
                Objects.requireNonNull(terminalError, "terminalError");
            }
        }
    }

    record Entry(Message.ToolResult msg, ToolResult result, Usage usage, long durationMs, JiException terminalError) {}

    private record IndexedEntry(int index, Content.ToolCall call, Entry entry) {}

    BatchResult run(ToolExecutionMode mode, List<Content.ToolCall> calls, String parentId, Consumer<Entry> onResult) {
        if (mode == ToolExecutionMode.SEQUENTIAL || calls.size() <= 1) {
            return runSequential(calls, parentId, onResult);
        }
        Usage usage = Usage.ZERO;
        int i = 0;
        while (i < calls.size()) {
            if (i > 0 && steeringPending.getAsBoolean()) {
                skipRemaining(calls, i, STEERING_SKIP_REASON, parentId, onResult);
                return new BatchResult(usage, new BatchOutcome.Completed());
            }
            boolean isBarrier = isSequentialTool(calls.get(i));
            int end = i + 1;
            if (!isBarrier) {
                while (end < calls.size() && !isSequentialTool(calls.get(end))) end++;
            }
            List<Content.ToolCall> segment = calls.subList(i, end);
            BatchResult seg = segment.size() == 1
                    ? runSequential(segment, parentId, onResult)
                    : runParallel(segment, parentId, onResult);
            usage = usage.plus(seg.usage());
            BatchOutcome outcome = seg.outcome();
            boolean stop = outcome instanceof BatchOutcome.Failed
                    || outcome instanceof BatchOutcome.Handoff
                    || outcome instanceof BatchOutcome.Terminated
                    || outcome instanceof BatchOutcome.Suspended;
            if (stop) {
                if (end < calls.size() && !(outcome instanceof BatchOutcome.Suspended)) {
                    skipRemaining(calls, end, skipReason(outcome), parentId, onResult);
                }
                return new BatchResult(usage, outcome);
            }
            i = end;
        }
        return new BatchResult(usage, new BatchOutcome.Completed());
    }

    private static String skipReason(BatchOutcome outcome) {
        if (outcome instanceof BatchOutcome.Failed failed) return terminalReason(failed.terminalError());
        return outcome instanceof BatchOutcome.Handoff
                ? "Skipped after handoff transfer."
                : "Skipped after terminating tool result.";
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
        boolean suspended;
        final Map<String, String> suspendMetadata = new LinkedHashMap<>();

        Settlement(boolean nonEmpty) {
            this.allTerminating = nonEmpty;
        }

        void record(Entry e) {
            usage = usage.plus(e.usage());
            Effect effect = e.result().effect();
            if (effect instanceof Effect.Suspend signal) {
                suspended = true;
                String prefix = e.msg().toolCallId() + ".";
                signal.metadata().forEach((key, value) -> suspendMetadata.put(prefix + key, value));
                allTerminating = false;
                return;
            }
            if (handoff == null && effect instanceof Effect.Handoff transfer) handoff = transfer.transfer();
            if (e.terminalError() != null) {
                if (terminalError == null) terminalError = e.terminalError();
                allTerminating = false;
            } else if (effect instanceof Effect.Terminate) {
                if (e.result().isError()) hardTerminated = true;
            } else {
                allTerminating = false;
            }
        }

        boolean shouldStop() {
            return terminalError != null || handoff != null || hardTerminated || suspended;
        }

        String skipReason() {
            if (terminalError != null) return terminalReason(terminalError);
            return handoff != null ? "Skipped after handoff transfer." : "Skipped after terminating tool result.";
        }

        boolean hasHigherPriorityThanSuspend() {
            return terminalError != null || handoff != null || hardTerminated;
        }

        BatchResult finish() {
            BatchOutcome outcome;
            if (terminalError != null) outcome = new BatchOutcome.Failed(terminalError);
            else if (handoff != null) outcome = new BatchOutcome.Handoff(handoff);
            else if (hardTerminated || allTerminating) outcome = new BatchOutcome.Terminated();
            else if (suspended) outcome = new BatchOutcome.Suspended(suspendMetadata);
            else outcome = new BatchOutcome.Completed();
            return new BatchResult(usage, outcome);
        }
    }

    private boolean isSequentialTool(Content.ToolCall call) {
        AgentTool<?> tool = declaredTools.get(call.name());
        if (tool == null) return false;
        return switch (tool.concurrency()) {
            case SEQUENTIAL -> true;
            case PARALLEL -> false;
            case AUTO -> tool.metadata().annotations().destructive();
        };
    }

    private BatchResult runSequential(List<Content.ToolCall> calls, String parentId, Consumer<Entry> onResult) {
        Settlement settlement = new Settlement(!calls.isEmpty());
        for (int i = 0; i < calls.size(); i++) {
            if (i > 0 && steeringPending.getAsBoolean()) {
                skipRemaining(calls, i, STEERING_SKIP_REASON, parentId, onResult);
                return new BatchResult(settlement.usage, new BatchOutcome.Completed());
            }
            Content.ToolCall c = calls.get(i);
            emit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
            Entry e = executeTimed(c, declaredTools, parentId, emit, 0, cancel);
            emit.accept(new AgentEvent.ToolExecutionEnd(c, e.result(), e.durationMs(), parentId));
            settlement.record(e);
            if (e.result().isSuspended()) {
                return settlement.finish();
            }
            onResult.accept(e);
            if (settlement.shouldStop()) {
                skipRemaining(calls, i + 1, settlement.skipReason(), parentId, onResult);
                return settlement.finish();
            }
        }
        return settlement.finish();
    }

    private BatchResult runParallel(List<Content.ToolCall> calls, String parentId, Consumer<Entry> onResult) {
        Entry[] ordered = new Entry[calls.size()];
        boolean[] endEmitted = new boolean[calls.size()];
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
        Executor exec = executor == null ? Agent.DEFAULT_EXECUTOR : executor;
        var completion = new ExecutorCompletionService<IndexedEntry>(exec);
        try {
            for (int i = 0; i < calls.size(); i++) {
                Content.ToolCall c = calls.get(i);
                serialEmit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
                int idx = i;
                try {
                    completion.submit(() -> {
                        Entry e = executeTimed(c, declaredTools, parentId, serialEmit, 0, cancel);
                        if (e.terminalError() != null) cancel.cancel();
                        return new IndexedEntry(idx, c, e);
                    });
                    submitted++;
                } catch (RejectedExecutionException rejected) {
                    Entry e = skippedEntry(c, "Executor rejected tool task", 0, null);
                    serialEmit.accept(new AgentEvent.ToolExecutionEnd(c, e.result(), e.durationMs(), parentId));
                    ordered[idx] = e;
                    endEmitted[idx] = true;
                }
            }
        } catch (RuntimeException | Error submitFailure) {
            if (submitted > 0) {
                cancel.cancel();
                drainRemaining(completion, submitted, calls, ordered, endEmitted, parentId, serialEmit);
            }
            throw submitFailure;
        }
        boolean interrupted = drainRemaining(completion, submitted, calls, ordered, endEmitted, parentId, serialEmit);
        if (interrupted) Thread.currentThread().interrupt();
        Settlement settlement = new Settlement(!calls.isEmpty());
        for (int k = 0; k < calls.size(); k++) {
            if (ordered[k] == null) {
                Content.ToolCall c = calls.get(k);
                ordered[k] = skippedEntry(c, "Skipped due to cancellation.", 0, null);
                serialEmit.accept(new AgentEvent.ToolExecutionEnd(c, ordered[k].result(), 0, parentId));
                endEmitted[k] = true;
            }
            settlement.record(ordered[k]);
        }
        if (settlement.suspended && settlement.hasHigherPriorityThanSuspend()) {
            for (int k = 0; k < calls.size(); k++) {
                if (ordered[k].result().isSuspended()) {
                    ordered[k] = skippedEntry(calls.get(k), settlement.skipReason(), 0, null);
                }
            }
            settlement.suspended = false;
            settlement.suspendMetadata.clear();
        }
        for (int k = 0; k < calls.size(); k++) {
            if (!endEmitted[k]) {
                serialEmit.accept(new AgentEvent.ToolExecutionEnd(
                        calls.get(k), ordered[k].result(), ordered[k].durationMs(), parentId));
                endEmitted[k] = true;
            }
        }
        for (int k = 0; k < calls.size(); k++) {
            Entry e = ordered[k];
            if (!e.result().isSuspended()) onResult.accept(e);
        }
        return settlement.finish();
    }

    private boolean drainRemaining(
            ExecutorCompletionService<IndexedEntry> completion,
            int submitted,
            List<Content.ToolCall> calls,
            Entry[] ordered,
            boolean[] endEmitted,
            String parentId,
            Consumer<AgentEvent> serialEmit) {
        boolean interrupted = false;
        int remaining = submitted;
        while (remaining > 0) {
            try {
                IndexedEntry finished = completion.take().get();
                remaining--;
                Entry e = finished.entry();
                ordered[finished.index()] = e;
                if (!e.result().isSuspended()) {
                    serialEmit.accept(
                            new AgentEvent.ToolExecutionEnd(finished.call(), e.result(), e.durationMs(), parentId));
                    endEmitted[finished.index()] = true;
                }
            } catch (InterruptedException ex) {
                interrupted = true;
                cancel.cancel();
            } catch (Exception ex) {
                remaining--;
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                if (cause instanceof VirtualMachineError vme) throw vme;
                if (cause instanceof JiException ji && isTerminal(ji)) cancel.cancel();
            }
        }
        return interrupted;
    }

    @SuppressWarnings("unchecked")
    private <I> Entry executeTimed(
            Content.ToolCall call,
            Map<String, AgentTool<?>> scope,
            String parentId,
            Consumer<AgentEvent> sink,
            int depth,
            CancellationToken callCancel) {
        if (callCancel.isCancelled()) {
            return skippedEntry(
                    call,
                    "Skipped due to cancellation.",
                    0,
                    depth > 0 ? new JiException(JiException.Code.ABORTED, "Nested tool call cancelled") : null);
        }
        long t0 = System.nanoTime();
        Approval.Decision resumed = resumedDecisions.get(call.id());
        AtomicReference<Usage> nestedUsage = new AtomicReference<>(Usage.ZERO);
        try {
            AgentTool<I> tool = (AgentTool<I>) scope.get(call.name());
            if (tool == null || tool.metadata().exposure() == AgentTool.Exposure.HIDDEN) {
                if (resumed instanceof Approval.Decision.Denied denied) {
                    return entryOf(
                            call,
                            ToolResult.error(denied.reason())
                                    .withEffect(denied.terminate() ? new Effect.Terminate() : new Effect.None()),
                            Usage.ZERO,
                            t0);
                }
                return entryOf(call, ToolResult.error(unknownToolMessage(call.name(), scope)), Usage.ZERO, t0);
            }
            callCancel.throwIfCancelled();
            Map<String, Object> requestArguments = call.arguments();
            if (resumed instanceof Approval.Decision.Approved approved && approved.modifiedArguments() != null) {
                requestArguments = approved.modifiedArguments();
            }
            Map<String, Object> validated = resumed instanceof Approval.Decision.Denied
                    ? JsonCodec.immutableMap(requestArguments)
                    : tool.parameters().validateToolArguments(tool.name(), tool.prepareArguments(requestArguments));
            CallMeta meta = new CallMeta(sessionId, turn, callCancel, runContext, errorHandler);
            ToolCall initial = new ToolCall(meta, parentId, call, tool, validated, resumed);
            ToolResult res = Chain.execute(interceptors, AgentInterceptor::interceptTool, initial, tc -> {
                if (resumed instanceof Approval.Decision.Denied denied) {
                    return ToolResult.error(denied.reason())
                            .withEffect(denied.terminate() ? new Effect.Terminate() : new Effect.None());
                }
                return invokeTool(tool, tc, initial.arguments(), call, parentId, sink, depth, nestedUsage, callCancel);
            });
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
            AtomicReference<Usage> nestedUsage,
            CancellationToken callCancel) {
        AtomicBoolean progressOpen = new AtomicBoolean(true);
        try {
            callCancel.throwIfCancelled();
            Map<String, Object> args = tc.arguments() == validatedInitialArgs
                    ? validatedInitialArgs
                    : tool.parameters().validateToolArguments(tool.name(), tool.prepareArguments(tc.arguments()));
            AtomicInteger nestedSeq = new AtomicInteger();
            AgentTool.ToolCaller nestedCaller = new AgentTool.ToolCaller() {
                @Override
                public ToolResult call(String nestedName, Map<String, Object> nestedArgs) {
                    return invokeNested(nestedName, nestedArgs, null);
                }

                @Override
                public ToolResult call(
                        String nestedName, Map<String, Object> nestedArgs, CancellationToken nestedCancel) {
                    return invokeNested(nestedName, nestedArgs, nestedCancel);
                }

                private ToolResult invokeNested(
                        String nestedName, Map<String, Object> nestedArgs, CancellationToken nestedCancel) {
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
                    Entry e;
                    if (nestedCancel == null || nestedCancel == callCancel) {
                        e = executeTimed(nestedCall, callableTools, call.id(), sink, depth + 1, callCancel);
                    } else {
                        try (CancellationToken scoped = CancellationToken.linked(callCancel, nestedCancel)) {
                            e = executeTimed(nestedCall, callableTools, call.id(), sink, depth + 1, scoped);
                        }
                    }
                    sink.accept(new AgentEvent.ToolExecutionEnd(nestedCall, e.result(), e.durationMs(), call.id()));
                    nestedUsage.accumulateAndGet(e.usage(), Usage::plus);
                    if (e.terminalError() != null) throw e.terminalError();
                    if (e.result().isSuspended()) {
                        return ToolResult.error("Nested tool call \"" + nestedName
                                + "\" cannot suspend; only top-level tool calls are durable");
                    }
                    return e.result();
                }
            };
            var ctx = new AgentTool.Context(
                    sessionId,
                    call.id(),
                    parentId,
                    call.name(),
                    callCancel,
                    runContext,
                    usageReporter,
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
                message,
                new ToolResult(message.content(), true, new Effect.None(), null, null),
                Usage.ZERO,
                ms,
                terminalError);
    }

    private static long elapsedMs(long t0) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    }

    private static boolean isTerminal(JiException error) {
        return error.is(JiException.Code.ABORTED)
                || error.is(JiException.Code.TIMEOUT)
                || error.is(JiException.Code.GUARDRAIL)
                || error.is(JiException.Code.INVALID_CONFIG);
    }

    private static String terminalReason(JiException error) {
        if (error.is(JiException.Code.TIMEOUT)) return "Operation timed out";
        if (error.is(JiException.Code.GUARDRAIL) || error.is(JiException.Code.INVALID_CONFIG)) return messageOf(error);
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
