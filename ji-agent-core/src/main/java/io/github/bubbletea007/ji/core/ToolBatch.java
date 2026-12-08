package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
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

    record Batch(Usage usage, boolean terminated, JiException terminalError) {}

    private record Entry(
            Message.ToolResult msg, ToolResult result, Usage usage, long durationMs, JiException terminalError) {}

    private record IndexedEntry(int index, Content.ToolCall call, Entry entry) {}

    Batch run(
            ToolExecutionMode mode,
            List<Content.ToolCall> calls,
            String parentId,
            Consumer<Message.ToolResult> onResult) {
        boolean forceSeq = mode == ToolExecutionMode.SEQUENTIAL
                || calls.size() <= 1
                || calls.stream()
                        .map(c -> declaredTools.get(c.name()))
                        .anyMatch(t -> t != null && t.executionMode() == ToolExecutionMode.SEQUENTIAL);
        return forceSeq ? runSequential(calls, parentId, onResult) : runParallel(calls, parentId, onResult);
    }

    private Batch runSequential(List<Content.ToolCall> calls, String parentId, Consumer<Message.ToolResult> onResult) {
        Usage usage = Usage.ZERO;
        boolean allTerminating = !calls.isEmpty();
        boolean hardTerminated = false;
        for (int i = 0; i < calls.size(); i++) {
            Content.ToolCall c = calls.get(i);
            emit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
            Entry e = executeTimed(c, declaredTools, parentId, emit, 0);
            emit.accept(new AgentEvent.ToolExecutionEnd(c, e.result(), e.durationMs(), parentId));
            onResult.accept(e.msg());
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
                    onResult.accept(sk.msg());
                }
                return new Batch(usage, e.terminalError() == null, e.terminalError());
            }
            if (!e.result().terminating()) allTerminating = false;
        }
        return new Batch(usage, allTerminating || hardTerminated, null);
    }

    private Batch runParallel(List<Content.ToolCall> calls, String parentId, Consumer<Message.ToolResult> onResult) {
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
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var completion = new ExecutorCompletionService<IndexedEntry>(exec);
            for (int i = 0; i < calls.size(); i++) {
                Content.ToolCall c = calls.get(i);
                serialEmit.accept(new AgentEvent.ToolExecutionStart(c, parentId));
                int idx = i;
                submitted++;
                completion.submit(() -> {
                    Entry e = executeTimed(c, declaredTools, parentId, serialEmit, 0);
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
            onResult.accept(e.msg());
            usage = usage.plus(e.usage());
            if (e.terminalError() != null) {
                if (terminalError == null) terminalError = e.terminalError();
                allTerminating = false;
            } else {
                if (e.result().isError() && e.result().terminating()) hardTerminated = true;
                if (!e.result().terminating()) allTerminating = false;
            }
        }
        return new Batch(usage, (allTerminating || hardTerminated) && terminalError == null, terminalError);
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
                return entryOf(call, ToolResult.error("Unknown tool: " + call.name()), Usage.ZERO, t0);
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
        return error.is(JiException.Code.ABORTED) || error.is(JiException.Code.TIMEOUT);
    }

    private static String terminalReason(JiException error) {
        return error.is(JiException.Code.TIMEOUT) ? "Operation timed out" : "Operation aborted";
    }

    static String messageOf(Throwable t) {
        String m = t.getMessage();
        return m != null && !m.isBlank() ? m : t.getClass().getSimpleName();
    }
}
