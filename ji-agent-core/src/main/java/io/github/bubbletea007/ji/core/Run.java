package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Context;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentInterceptor.Chain;
import io.github.bubbletea007.ji.core.AgentInterceptor.ModelCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.RunCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnOutcome;

/**
 * Package-private per-invocation execution state and four-stage onion turn loop
 * ({@code Run -> Turn -> Model -> Tool}).
 */
final class Run {
    private static final ScheduledThreadPoolExecutor SCHEDULER = createScheduler();

    private static ScheduledThreadPoolExecutor createScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "ji-agent-timeout");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    record Config(
            ChatOptions options,
            List<AgentTool<?>> extraTools,
            List<AgentInterceptor> extraInterceptors,
            AgentEvent.Listener events,
            CancellationToken cancellation,
            String parentToolCallId) {
        static final Config EMPTY = new Config(null, List.of(), List.of(), AgentEvent.Listener.NONE, null, null);

        Config {
            extraTools = extraTools == null ? List.of() : List.copyOf(extraTools);
            extraInterceptors = extraInterceptors == null ? List.of() : List.copyOf(extraInterceptors);
            events = AgentEvent.Listener.safe(events);
        }
    }

    @FunctionalInterface
    interface Invoker<C, R> {
        R invoke(AgentInterceptor interceptor, C call, Chain<C, R> next);
    }

    private static final class TurnTracker {
        boolean started;
        boolean batchTerminated;
        boolean hadToolCalls;
        Message.Assistant reply;
        List<Message.ToolResult> toolResults = List.of();
        Throwable failure;
    }

    private final Agent agent;
    private final AgentSession session;
    private final Config config;
    private final List<AgentInterceptor> interceptors;
    private final AgentEvent.Listener emit;
    private final Thread thread;
    private final CancellationToken cancel;
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    private final AtomicBoolean timedOut = new AtomicBoolean();
    private final Set<String> pendingToolIds = ConcurrentHashMap.newKeySet();
    private volatile LivePartial livePartial;
    private List<Message> history;
    private final List<Message> newMessages = new ArrayList<>();
    private String runPromptBase;
    private String runPromptOverride;
    private Usage totalUsage = Usage.ZERO;
    private long firstTokenMs = -1;
    private long modelDurationMs;
    private long toolDurationMs;
    private int toolCalls;
    private int toolErrors;
    private int eagerToolHits;

    Run(AgentSession session, Config config) {
        this.agent = session.agent();
        this.session = session;
        this.config = config;
        this.thread = Thread.currentThread();
        this.cancel = CancellationToken.linked(config.cancellation());
        List<AgentInterceptor> all = new ArrayList<>(
                agent.interceptors().size() + config.extraInterceptors().size());
        all.addAll(agent.interceptors());
        all.addAll(config.extraInterceptors());
        this.interceptors = List.copyOf(all);
        AgentEvent.Listener downstream = AgentEvent.Listener.safe(session::emit).andThen(config.events());
        this.emit = event -> {
            if (event instanceof AgentEvent.ToolExecutionStart s)
                pendingToolIds.add(s.toolCall().id());
            else if (event instanceof AgentEvent.ToolExecutionEnd e)
                pendingToolIds.remove(e.toolCall().id());
            downstream.accept(event);
        };
    }

    Thread thread() {
        return thread;
    }

    void abort() {
        cancel.cancel();
    }

    void awaitDone() {
        done.join();
    }

    void finish() {
        livePartial = null;
        pendingToolIds.clear();
        cancel.close();
        done.complete(null);
    }

    AgentSession.RuntimeState runtimeState(Throwable lastError) {
        LivePartial partial = livePartial;
        return new AgentSession.RuntimeState(
                true, partial != null ? partial.snapshot() : null, pendingToolIds, lastError);
    }

    AgentResponse execute(List<Message> inputMessages, boolean skipInitialSteeringPoll) {
        emit.accept(new AgentEvent.AgentStart(session.id()));
        try {
            String initialPrompt = session.systemPrompt();
            RunCall runCall = new RunCall(session.id(), agent, inputMessages, initialPrompt, List.of(), cancel);

            AgentResponse response = buildChain(interceptors, AgentInterceptor::interceptRun, c -> {
                        this.history = new ArrayList<>(session.history().snapshot());
                        if (!Objects.equals(c.systemPrompt(), initialPrompt)) {
                            this.runPromptBase = initialPrompt;
                            this.runPromptOverride = c.systemPrompt();
                        }
                        List<Message> initial = new ArrayList<>(
                                c.inputMessages().size() + c.injectedMessages().size());
                        initial.addAll(c.inputMessages());
                        initial.addAll(c.injectedMessages());
                        return executeLoop(initial, skipInitialSteeringPoll);
                    })
                    .proceed(runCall);

            emit.accept(new AgentEvent.AgentEnd(response));
            return response;
        } catch (RuntimeException | Error error) {
            emit.accept(new AgentEvent.AgentFailed(error));
            throw error;
        }
    }

    private AgentResponse executeLoop(List<Message> initialMessages, boolean skipInitialSteeringPoll) {
        Instant started = Instant.now();
        ScheduledFuture<?> timer = scheduleTimeout(agent.runTimeout());
        try {
            List<Message> pending = new ArrayList<>(initialMessages);
            boolean steeringAlreadyPolled = skipInitialSteeringPoll;
            Message.Assistant last = null;
            TurnOutcome lastOutcome = null;
            int turn = 0;

            while (true) {
                checkGuards(turn);
                int currentTurn = ++turn;

                SessionState baseState = session.state();
                if (runPromptOverride != null && Objects.equals(baseState.systemPrompt(), runPromptBase)) {
                    baseState = baseState.withSystemPrompt(runPromptOverride);
                }

                TurnCall turnCall = new TurnCall(
                        session.id(),
                        currentTurn,
                        baseState,
                        List.copyOf(pending),
                        Optional.ofNullable(lastOutcome),
                        cancel);
                pending.clear();

                boolean pollSteeringThisTurn = !steeringAlreadyPolled;
                steeringAlreadyPolled = false;

                TurnTracker tracker = new TurnTracker();
                TurnOutcome outcome = null;
                try {
                    outcome = buildChain(
                                    interceptors,
                                    AgentInterceptor::interceptTurn,
                                    tc -> executeSingleTurn(tc, pollSteeringThisTurn, tracker))
                            .proceed(turnCall);
                } finally {
                    livePartial = null;
                    if (tracker.started) {
                        Message.Assistant endReply =
                                outcome != null && outcome.assistant() != null ? outcome.assistant() : tracker.reply;
                        List<Message.ToolResult> endTools =
                                outcome != null ? outcome.toolResults() : tracker.toolResults;
                        emit.accept(new AgentEvent.TurnEnd(currentTurn, endReply, endTools));
                    }
                }

                if (tracker.failure != null) {
                    if (tracker.failure instanceof RuntimeException re) throw re;
                    throw (Error) tracker.failure;
                }

                checkAbortOrTimeout();
                lastOutcome = outcome;
                last = outcome != null ? outcome.assistant() : null;

                if (last == null || last.isError() || outcome.action() == TurnOutcome.Action.END) break;

                if (tracker.batchTerminated) {
                    if (outcome.action() == TurnOutcome.Action.CONTINUE) {
                        pending.addAll(outcome.followUpMessages());
                        continue;
                    }
                    break;
                }

                List<Message> extraFollowUps = outcome.followUpMessages();
                if (!tracker.hadToolCalls) {
                    List<Message> next = extraFollowUps;
                    if (next.isEmpty()) {
                        next = session.drainSteering();
                        if (!next.isEmpty()) steeringAlreadyPolled = true;
                    }
                    if (next.isEmpty()) next = session.drainFollowUp();
                    if (!next.isEmpty()) {
                        pending.addAll(next);
                        continue;
                    }
                    if (outcome.action() == TurnOutcome.Action.CONTINUE) continue;
                    break;
                } else {
                    pending.addAll(extraFollowUps);
                    List<Message> steered = session.drainSteering();
                    if (!steered.isEmpty()) {
                        pending.addAll(steered);
                        steeringAlreadyPolled = true;
                    }
                }
            }

            return new AgentResponse(
                    last,
                    newMessages,
                    history,
                    totalUsage,
                    turn,
                    Duration.between(started, Instant.now()),
                    new AgentResponse.Metrics(
                            firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors, eagerToolHits));
        } catch (JiException e) {
            JiException normalized = normalizeTimeout(e);
            throw normalized != null ? normalized : e;
        } finally {
            if (timer != null) timer.cancel(false);
        }
    }

    private TurnOutcome executeSingleTurn(TurnCall tc, boolean pollSteering, TurnTracker tracker) {
        SessionState effState = tc.state();
        AtomicReference<ModelInfo> activeModelInfo =
                new AtomicReference<>(effState.model().info());
        List<Message.ToolResult> turnToolResults = new ArrayList<>();
        AtomicBoolean modelStarted = new AtomicBoolean();
        AtomicReference<ToolBatch.EagerDispatcher> eagerRef = new AtomicReference<>();
        Message.Assistant turnReply = null;

        tracker.started = true;
        emit.accept(new AgentEvent.TurnStart(tc.turn()));
        try {
            if (!tc.pendingMessages().isEmpty()) commit(tc.pendingMessages(), true);
            if (pollSteering) {
                List<Message> steered = session.drainSteering();
                if (!steered.isEmpty()) commit(steered, true);
            }

            Map<String, AgentTool<?>> declared = new LinkedHashMap<>();
            Map<String, AgentTool<?>> callable = new LinkedHashMap<>();
            resolveTools(effState, declared, callable);

            Message.Assistant reply =
                    invokeModel(tc.turn(), effState, declared, callable, modelStarted, activeModelInfo, eagerRef);
            turnReply = reply;
            tracker.reply = reply;
            totalUsage = totalUsage.plus(reply.usage());
            commitOne(reply, !modelStarted.get());

            List<Content.ToolCall> calls = reply.isError() ? List.of() : reply.toolCalls();
            tracker.hadToolCalls = !calls.isEmpty();
            if (!calls.isEmpty()) {
                if (cancel.isCancelled() || timedOut.get()) {
                    discardEager(eagerRef);
                    commitSkippedToolCalls(calls, turnToolResults);
                    checkAbortOrTimeout();
                }
                if (reply.stopReason() == StopReason.LENGTH) {
                    discardEager(eagerRef);
                    List<Message.ToolResult> truncated = failTruncatedToolCalls(calls);
                    turnToolResults.addAll(truncated);
                    commit(truncated, true);
                } else {
                    long toolT0 = System.nanoTime();
                    ToolBatch.Batch batch;
                    try (ToolBatch.EagerDispatcher eager = eagerRef.getAndSet(null)) {
                        batch = new ToolBatch(
                                        interceptors,
                                        session.id(),
                                        tc.turn(),
                                        declared,
                                        callable,
                                        cancel,
                                        session.signals(),
                                        emit)
                                .run(agent.toolExecutionMode(), calls, config.parentToolCallId(), eager, entry -> {
                                    Message.ToolResult msg = entry.msg();
                                    toolCalls++;
                                    if (msg.isError()) toolErrors++;
                                    turnToolResults.add(msg);
                                    commitOne(msg, true);
                                    if (entry.usage() != null && entry.usage().totalTokens() > 0) {
                                        String provider = null;
                                        String modelId = null;
                                        if (entry.result().details() instanceof AgentResponse sub
                                                && sub.finalMessage() != null) {
                                            provider = sub.finalMessage().provider();
                                            modelId = sub.finalMessage().model();
                                        }
                                        session.history()
                                                .appendUsage(
                                                        "tool:" + msg.toolName(), provider, modelId, entry.usage());
                                    }
                                });
                    } finally {
                        toolDurationMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - toolT0);
                    }
                    totalUsage = totalUsage.plus(batch.usage());
                    eagerToolHits += batch.eagerHits();
                    tracker.batchTerminated = batch.terminated();
                    if (batch.terminalError() != null) throw batch.terminalError();
                }
            } else {
                discardEager(eagerRef);
                checkAbortOrTimeout();
            }

            tracker.toolResults = List.copyOf(turnToolResults);
            return new TurnOutcome(
                    session.id(),
                    tc.turn(),
                    reply,
                    tracker.toolResults,
                    history,
                    totalUsage,
                    cancel,
                    TurnOutcome.Action.DEFAULT,
                    List.of());
        } catch (RuntimeException | Error error) {
            discardEager(eagerRef);
            livePartial = null;
            JiException normalized = normalizeTimeout(error);
            if (turnReply == null) {
                boolean isAborted = cancel.isCancelled() && !timedOut.get();
                ModelInfo info = activeModelInfo.get();
                String errMsg = normalized != null ? normalized.getMessage() : ToolBatch.messageOf(error);
                turnReply = new Message.Assistant(
                        List.of(),
                        info.provider(),
                        info.id(),
                        Usage.ZERO,
                        isAborted ? StopReason.ABORTED : StopReason.ERROR,
                        errMsg);
                commitOne(turnReply, !modelStarted.get());
            }
            tracker.reply = turnReply;
            tracker.toolResults = List.copyOf(turnToolResults);
            tracker.failure = normalized != null ? normalized : error;
            return new TurnOutcome(
                    session.id(),
                    tc.turn(),
                    turnReply,
                    tracker.toolResults,
                    history,
                    totalUsage,
                    cancel,
                    TurnOutcome.Action.END,
                    List.of());
        }
    }

    private void commitSkippedToolCalls(List<Content.ToolCall> calls, List<Message.ToolResult> out) {
        String parentId = config.parentToolCallId();
        String reason = timedOut.get() ? "Operation timed out" : "Operation aborted";
        for (Content.ToolCall call : calls) {
            emit.accept(new AgentEvent.ToolExecutionStart(call, parentId));
            ToolResult err = ToolResult.error(reason);
            emit.accept(new AgentEvent.ToolExecutionEnd(call, err, 0, parentId));
            Message.ToolResult msg = Message.toolResult(call.id(), call.name(), err.content(), true);
            toolCalls++;
            toolErrors++;
            out.add(msg);
            commitOne(msg, true);
        }
    }

    private JiException normalizeTimeout(Throwable error) {
        if (error instanceof JiException e && timedOut.get() && e.is(JiException.Code.ABORTED)) {
            return new JiException(JiException.Code.TIMEOUT, "Run exceeded " + agent.runTimeout(), e);
        }
        return null;
    }

    private void resolveTools(
            SessionState cur, Map<String, AgentTool<?>> declared, Map<String, AgentTool<?>> callable) {
        Set<String> filter = cur.activeTools();
        for (AgentTool<?> t : agent.tools()) {
            AgentTool.Exposure exp = t.metadata().exposure();
            boolean active = filter != null
                    ? (filter.contains(t.name()) && exp != AgentTool.Exposure.HIDDEN)
                    : exp.isModelVisible();
            if (active) declared.put(t.name(), t);
            if (exp.isNestedCallable()) callable.put(t.name(), t);
        }
        for (AgentTool<?> t : config.extraTools()) {
            AgentTool.Exposure exp = t.metadata().exposure();
            if (exp.isModelVisible()) declared.put(t.name(), t);
            if (exp.isNestedCallable()) callable.put(t.name(), t);
        }
    }

    private static String assembleSystemPrompt(String basePrompt, Collection<AgentTool<?>> declaredTools) {
        List<String> guidelines = new ArrayList<>();
        for (AgentTool<?> tool : declaredTools) {
            if (tool.metadata().exposure() == AgentTool.Exposure.HIDDEN) continue;
            for (String g : tool.metadata().promptGuidelines()) {
                if (g != null && !g.isBlank()) guidelines.add(g.trim());
            }
        }
        String base = basePrompt == null ? "" : basePrompt;
        if (guidelines.isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base);
        if (!sb.isEmpty()) sb.append("\n\n");
        sb.append("# Tool Guidelines\n");
        for (String g : guidelines) sb.append("- ").append(g).append('\n');
        return sb.toString().trim();
    }

    private ChatOptions resolveTurnOptions(ThinkingLevel turnThinkingLevel) {
        ChatOptions base = agent.options();
        if (turnThinkingLevel != base.thinkingLevel()) {
            base = base.toBuilder().thinkingLevel(turnThinkingLevel).build();
        }
        return base.merge(config.options());
    }

    private List<Message.ToolResult> failTruncatedToolCalls(List<Content.ToolCall> calls) {
        String parentId = config.parentToolCallId();
        List<Message.ToolResult> results = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) {
            emit.accept(new AgentEvent.ToolExecutionStart(call, parentId));
            ToolResult err = ToolResult.error("Tool call \""
                    + call.name()
                    + "\" was not executed: the response hit the output token limit, so its arguments may be "
                    + "truncated. Re-issue the tool call with complete arguments.");
            emit.accept(new AgentEvent.ToolExecutionEnd(call, err, 0, parentId));
            toolCalls++;
            toolErrors++;
            results.add(Message.toolResult(call.id(), call.name(), err.content(), true));
        }
        return List.copyOf(results);
    }

    private static void discardEager(AtomicReference<ToolBatch.EagerDispatcher> ref) {
        ToolBatch.EagerDispatcher existing = ref.getAndSet(null);
        if (existing != null) existing.discardAll();
    }

    private Message.Assistant invokeModel(
            int turn,
            SessionState state,
            Map<String, AgentTool<?>> declared,
            Map<String, AgentTool<?>> callable,
            AtomicBoolean modelStarted,
            AtomicReference<ModelInfo> activeModelInfo,
            AtomicReference<ToolBatch.EagerDispatcher> eagerRef) {
        List<AgentTool<?>> initialTools = List.copyOf(declared.values());
        String initialPrompt = assembleSystemPrompt(state.systemPrompt(), initialTools);
        var req = new ChatModel.Request(
                state.model().info(),
                Context.of(initialPrompt, history, AgentTool.declarations(initialTools)),
                resolveTurnOptions(state.thinkingLevel()),
                session.id());
        var call = new ModelCall(session.id(), turn, state.model(), req, initialTools, cancel);
        var binding = new ModelCall.CompactionBinding(() -> session.history().snapshot(), (compReq, summarizer) -> {
            AtomicReference<Usage> compactUsage = new AtomicReference<>();
            Optional<List<Message>> applied = session.history().compact(compReq, () -> {
                Compaction c = summarizer.get();
                if (c != null) compactUsage.set(c.usage());
                return c;
            });
            if (compactUsage.get() != null) totalUsage = totalUsage.plus(compactUsage.get());
            applied.ifPresent(compacted -> {
                history.clear();
                history.addAll(compacted);
            });
            return applied;
        });

        ModelCall.CompactionBinding previous = ModelCall.ACTIVE_COMPACTOR.get();
        ModelCall.ACTIVE_COMPACTOR.set(binding);
        try {
            return buildChain(interceptors, AgentInterceptor::interceptModel, c -> {
                        ChatModel.Request finalReq = c.request();
                        if (!c.tools().equals(initialTools)) {
                            for (String name : declared.keySet()) callable.remove(name);
                            declared.clear();
                            for (AgentTool<?> t : c.tools()) {
                                if (t.metadata().exposure() != AgentTool.Exposure.HIDDEN) declared.put(t.name(), t);
                                if (t.metadata().exposure().isNestedCallable()) callable.put(t.name(), t);
                            }
                            if (Objects.equals(finalReq.context().systemPrompt(), initialPrompt)) {
                                String refreshedPrompt = assembleSystemPrompt(state.systemPrompt(), declared.values());
                                finalReq = finalReq.withContext(Context.of(
                                        refreshedPrompt,
                                        finalReq.context().messages(),
                                        finalReq.context().tools()));
                            }
                        }
                        ModelInfo info = c.model().info();
                        activeModelInfo.set(info);
                        LivePartial partial = new LivePartial(info.provider(), info.id());
                        livePartial = partial;
                        if (modelStarted.compareAndSet(false, true)) {
                            emit.accept(new AgentEvent.MessageStart(partial.snapshot()));
                        }
                        discardEager(eagerRef);
                        ToolBatch.EagerDispatcher eager = agent.toolExecutionMode() == Agent.ToolExecutionMode.PARALLEL
                                ? new ToolBatch.EagerDispatcher(
                                        interceptors,
                                        session.id(),
                                        turn,
                                        Map.copyOf(declared),
                                        Map.copyOf(callable),
                                        c.cancellation(),
                                        session.signals(),
                                        config.parentToolCallId())
                                : null;
                        eagerRef.set(eager);
                        long modelT0 = System.nanoTime();
                        try {
                            return c.model().chat(finalReq, c.cancellation(), ev -> {
                                if (firstTokenMs < 0) {
                                    firstTokenMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0);
                                }
                                partial.apply(ev);
                                emit.accept(new AgentEvent.MessageUpdate(partial.snapshot(), ev));
                                if (eager != null && ev instanceof AssistantEvent.ToolCallEnd(var tc)) {
                                    eager.onToolCallEnd(tc);
                                }
                            });
                        } catch (RuntimeException | Error err) {
                            discardEager(eagerRef);
                            throw err;
                        } finally {
                            modelDurationMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0);
                            livePartial = null;
                        }
                    })
                    .proceed(call);
        } finally {
            if (previous == null) ModelCall.ACTIVE_COMPACTOR.remove();
            else ModelCall.ACTIVE_COMPACTOR.set(previous);
        }
    }

    private void commit(List<? extends Message> items, boolean emitStart) {
        for (Message m : items) commitOne(m, emitStart);
    }

    private void commitOne(Message m, boolean emitStart) {
        if (emitStart) emit.accept(new AgentEvent.MessageStart(m));
        history.add(m);
        newMessages.add(m);
        session.history().append(m);
        emit.accept(new AgentEvent.MessageEnd(m));
    }

    private void checkAbortOrTimeout() {
        if (timedOut.get()) throw new JiException(JiException.Code.TIMEOUT, "Run exceeded " + agent.runTimeout());
        if (cancel.isCancelled()) throw new JiException(JiException.Code.ABORTED, "Agent run aborted");
    }

    private void checkGuards(int turns) {
        checkAbortOrTimeout();
        if (agent.maxTurns() > 0 && turns >= agent.maxTurns()) {
            throw new JiException(JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTurns (" + agent.maxTurns() + ")");
        }
        if (agent.maxTotalTokens() > 0 && totalUsage.totalTokens() >= agent.maxTotalTokens()) {
            throw new JiException(
                    JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + agent.maxTotalTokens() + ")");
        }
    }

    static <C, R> Chain<C, R> buildChain(List<AgentInterceptor> list, Invoker<C, R> invoker, Chain<C, R> terminal) {
        Chain<C, R> cur = terminal;
        for (int i = list.size() - 1; i >= 0; i--) {
            AgentInterceptor interceptor = list.get(i);
            Chain<C, R> next = cur;
            cur = call -> invoker.invoke(interceptor, call, next);
        }
        return cur;
    }

    private ScheduledFuture<?> scheduleTimeout(Duration d) {
        return d == null || d.isNegative() || d.isZero()
                ? null
                : SCHEDULER.schedule(
                        () -> {
                            timedOut.set(true);
                            cancel.cancel();
                        },
                        d.toMillis(),
                        TimeUnit.MILLISECONDS);
    }

    private static final class LivePartial {
        private final String provider;
        private final String model;
        private final StringBuilder thinking = new StringBuilder();
        private final StringBuilder text = new StringBuilder();
        private final List<Content.ToolCall> toolCalls = new ArrayList<>();

        LivePartial(String provider, String model) {
            this.provider = provider;
            this.model = model;
        }

        synchronized void apply(AssistantEvent event) {
            switch (event) {
                case AssistantEvent.ThinkingDelta(var d) -> thinking.append(d);
                case AssistantEvent.TextDelta(var d) -> text.append(d);
                case AssistantEvent.ToolCallEnd(var tc) -> toolCalls.add(tc);
                case AssistantEvent.ToolCallDelta ignored -> {}
            }
        }

        synchronized Message.Assistant snapshot() {
            List<Content> blocks = new ArrayList<>(2 + toolCalls.size());
            if (!thinking.isEmpty()) blocks.add(Content.thinking(thinking.toString()));
            if (!text.isEmpty()) blocks.add(Content.text(text.toString()));
            blocks.addAll(toolCalls);
            return new Message.Assistant(blocks, provider, model, Usage.ZERO, StopReason.STOP, null);
        }
    }
}
