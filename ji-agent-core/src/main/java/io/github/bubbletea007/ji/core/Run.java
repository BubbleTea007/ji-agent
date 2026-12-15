package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentInterceptor.ModelCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.RunCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnOutcome;

/**
 * Package-private per-invocation execution state and four-stage onion turn loop
 * ({@code Run -> Turn -> Model -> Tool}) with native peer-to-peer {@link Handoff} support.
 */
final class Run {
    static final RunContext.Key<Consumer<Throwable>> ERROR_HANDLER_KEY = RunContext.Key.of("ji.internal.errorHandler");
    static final RunContext.Key<UsageSink> USAGE_SINK_KEY = RunContext.Key.of("ji.internal.usageSink");
    static final RunContext.Key<String> USAGE_PREFIX_KEY = RunContext.Key.of("ji.internal.usagePrefix");

    record Config(
            ChatOptions options,
            List<AgentTool<?>> extraTools,
            List<AgentInterceptor> extraInterceptors,
            List<Consumer<AgentEvent>> eventListeners,
            CancellationToken cancellation,
            String parentToolCallId,
            UsageSink usageSink,
            String sourcePrefix,
            SessionCheckpoint resumeFrom) {
        static final Config EMPTY = new Config(null, List.of(), List.of(), List.of(), null, null, null, "", null);

        Config {
            extraTools = extraTools == null ? List.of() : List.copyOf(extraTools);
            extraInterceptors = extraInterceptors == null ? List.of() : List.copyOf(extraInterceptors);
            eventListeners = eventListeners == null ? List.of() : List.copyOf(eventListeners);
            sourcePrefix = sourcePrefix == null ? "" : sourcePrefix;
        }

        Config withOptions(ChatOptions updated) {
            return new Config(
                    updated,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withTools(List<AgentTool<?>> updated) {
            return new Config(
                    options,
                    updated,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withInterceptors(List<AgentInterceptor> updated) {
            return new Config(
                    options,
                    extraTools,
                    updated,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withEventListeners(List<Consumer<AgentEvent>> updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    updated,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withCancellation(CancellationToken updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    updated,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withParentToolCallId(String updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    updated,
                    usageSink,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withUsageSink(UsageSink updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    updated,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withSourcePrefix(String updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    updated,
                    resumeFrom);
        }

        Config withResumeFrom(SessionCheckpoint updated) {
            return new Config(
                    options,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    cancellation,
                    parentToolCallId,
                    usageSink,
                    sourcePrefix,
                    updated);
        }
    }

    private static final class TurnTracker {
        boolean started;
        boolean batchTerminated;
        boolean hadToolCalls;
        boolean suspended;
        Map<String, String> suspendMetadata = Map.of();
        Handoff.Transfer handoff;
        Message.Assistant reply;
        List<Message.ToolResult> toolResults = List.of();
        Throwable failure;
    }

    private Agent agent;
    private final AgentSession session;
    private final Config config;
    private List<AgentInterceptor> interceptors;
    private final AgentEvent.Listener emit;
    private final Thread thread;
    private final CancellationToken cancel;
    private final RunContext runContext = new RunContext();
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    private final AtomicBoolean timedOut = new AtomicBoolean();
    private final Set<String> pendingToolIds = ConcurrentHashMap.newKeySet();
    private volatile LivePartial livePartial;
    private List<Message> history;
    private final List<Message> newMessages = new ArrayList<>();
    private String runPromptBase;
    private String runPromptOverride;
    private final AtomicReference<Usage> totalUsage = new AtomicReference<>(Usage.ZERO);
    private final Map<UsageKey, AtomicReference<Usage>> usageBreakdown = new ConcurrentHashMap<>();
    private final AtomicReference<JiException> budgetExceeded = new AtomicReference<>();
    private final String logicalRunId;
    private final UsageSink childUsageSink = this::recordChildUsage;
    private long firstTokenMs = -1;
    private long modelDurationMs;
    private long toolDurationMs;
    private int toolCalls;
    private int toolErrors;
    private boolean terminalCheckpointWritten;

    Run(AgentSession session, Config config) {
        this.agent = session.agent();
        this.session = session;
        this.config = config;
        this.thread = Thread.currentThread();
        this.cancel = CancellationToken.linked(config.cancellation());
        this.interceptors = mergeInterceptors(agent, config);
        SessionCheckpoint resumeFrom = config.resumeFrom();
        this.logicalRunId = resumeFrom != null
                ? resumeFrom.logicalRunId()
                : UUID.randomUUID().toString();
        if (resumeFrom != null) {
            totalUsage.set(resumeFrom.totalRunUsage());
            resumeFrom.runUsageByKey().forEach((key, usage) -> usageBreakdown.put(key, new AtomicReference<>(usage)));
        }
        Consumer<Throwable> onError = err -> session.agent().reportError(err);
        this.runContext.set(ERROR_HANDLER_KEY, onError);
        this.runContext.set(USAGE_SINK_KEY, childUsageSink);
        this.runContext.set(USAGE_PREFIX_KEY, config.sourcePrefix());
        AgentEvent.Listener downstream = AgentEvent.Listener.safe(session::emit, onError);
        for (Consumer<AgentEvent> listener : config.eventListeners()) {
            downstream = downstream.andThen(AgentEvent.Listener.safe(listener, onError));
        }
        AgentEvent.Listener finalDownstream = downstream;
        this.emit = event -> {
            if (event instanceof AgentEvent.ToolExecutionStart s)
                pendingToolIds.add(s.toolCall().id());
            else if (event instanceof AgentEvent.ToolExecutionEnd e)
                pendingToolIds.remove(e.toolCall().id());
            finalDownstream.accept(event);
        };
    }

    private static List<AgentInterceptor> mergeInterceptors(Agent a, Config cfg) {
        List<AgentInterceptor> all = new ArrayList<>(
                a.interceptors().size() + cfg.extraInterceptors().size());
        flattenInto(a.interceptors(), all);
        flattenInto(cfg.extraInterceptors(), all);
        return List.copyOf(all);
    }

    private static void flattenInto(List<AgentInterceptor> source, List<AgentInterceptor> target) {
        for (AgentInterceptor i : source) {
            if (i instanceof CompositeInterceptor c) target.addAll(c.members);
            else target.add(i);
        }
    }

    static AgentInterceptor compose(AgentInterceptor first, AgentInterceptor after) {
        List<AgentInterceptor> members = new ArrayList<>(4);
        if (first instanceof CompositeInterceptor c) members.addAll(c.members);
        else members.add(first);
        if (after instanceof CompositeInterceptor c) members.addAll(c.members);
        else members.add(after);
        return new CompositeInterceptor(List.copyOf(members));
    }

    private static final class CompositeInterceptor implements AgentInterceptor {
        final List<AgentInterceptor> members;

        CompositeInterceptor(List<AgentInterceptor> members) {
            this.members = members;
        }

        @Override
        public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
            return Chain.execute(members, AgentInterceptor::interceptRun, call, next::proceed);
        }

        @Override
        public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
            return Chain.execute(members, AgentInterceptor::interceptTurn, call, next::proceed);
        }

        @Override
        public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
            return Chain.execute(members, AgentInterceptor::interceptModel, call, next::proceed);
        }

        @Override
        public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
            return Chain.execute(members, AgentInterceptor::interceptTool, call, next::proceed);
        }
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
            RunCall runCall =
                    new RunCall(session.id(), agent, inputMessages, initialPrompt, List.of(), cancel, runContext);

            AgentResponse response = Chain.execute(interceptors, AgentInterceptor::interceptRun, runCall, c -> {
                this.history = new ArrayList<>(session.visibleHistory());
                if (!Objects.equals(c.systemPrompt(), initialPrompt)) {
                    this.runPromptBase = initialPrompt;
                    this.runPromptOverride = c.systemPrompt();
                }
                List<Message> initial = new ArrayList<>(
                        c.inputMessages().size() + c.injectedMessages().size());
                initial.addAll(c.inputMessages());
                initial.addAll(c.injectedMessages());
                return executeLoop(initial, skipInitialSteeringPoll);
            });

            emit.accept(new AgentEvent.AgentEnd(response));
            return response;
        } catch (RuntimeException | Error error) {
            emit.accept(new AgentEvent.AgentFailed(error));
            throw error;
        }
    }

    private record UsageEntry(String source, String provider, String model, Usage usage) {}

    private final class BatchCollector {
        private final List<ToolBatch.Entry> held = new ArrayList<>();
        private boolean holding;

        void onEntry(ToolBatch.Entry entry, List<Message.ToolResult> out) {
            toolCalls++;
            if (entry.msg().isError()) toolErrors++;
            out.add(entry.msg());
            if (!session.history().supportsCheckpoint()) {
                commitEntry(entry);
                return;
            }
            if (!holding && entry.result().effect() instanceof ToolResult.Effect.Terminate) {
                holding = true;
            }
            if (holding) held.add(entry);
            else commitEntry(entry);
        }

        void flushHeldNormally() {
            if (held.isEmpty()) {
                holding = false;
                return;
            }
            List<ToolBatch.Entry> entries = List.copyOf(held);
            held.clear();
            holding = false;
            for (ToolBatch.Entry entry : entries) commitEntry(entry);
        }

        void sealTerminated(int turn, int handoffs) {
            if (!holding) return;
            List<ToolBatch.Entry> entries = List.copyOf(held);
            held.clear();
            holding = false;
            for (ToolBatch.Entry entry : entries) {
                emit.accept(new AgentEvent.MessageStart(entry.msg()));
            }
            List<UsageEntry> usages = new ArrayList<>();
            for (ToolBatch.Entry entry : entries) {
                UsageEntry pending = toolUsage(entry);
                if (pending != null) {
                    recordUsage(pending.source(), pending.provider(), pending.model(), pending.usage());
                    usages.add(pending);
                }
            }
            SessionCheckpoint completed = completedCheckpoint(turn, handoffs);
            SessionCheckpoint.View view = session.history().checkpointView();
            List<Message.ToolResult> messages =
                    entries.stream().map(ToolBatch.Entry::msg).toList();
            session.history()
                    .appendCheckpoint(view.leafId(), completed, messages)
                    .orElseThrow(() ->
                            new JiException(JiException.Code.SESSION, "Completion checkpoint rejected: stale leaf"));
            for (ToolBatch.Entry entry : entries) {
                history.add(entry.msg());
                newMessages.add(entry.msg());
                emit.accept(new AgentEvent.MessageEnd(entry.msg()));
            }
            for (UsageEntry pending : usages) {
                session.history().appendUsage(pending.source(), pending.provider(), pending.model(), pending.usage());
            }
        }

        private void commitEntry(ToolBatch.Entry entry) {
            commitOne(entry.msg(), true);
            UsageEntry pending = toolUsage(entry);
            if (pending != null) {
                session.history().appendUsage(pending.source(), pending.provider(), pending.model(), pending.usage());
                recordUsage(pending.source(), pending.provider(), pending.model(), pending.usage());
            }
        }

        private UsageEntry toolUsage(ToolBatch.Entry entry) {
            Usage usage = entry.usage();
            if (usage == null || usage.totalTokens() <= 0) return null;
            String provider = null;
            String model = null;
            ToolResult effective = entry.result() == null ? ToolResult.text("") : entry.result();
            if (effective.details() instanceof AgentResponse sub && sub.finalMessage() != null) {
                provider = sub.finalMessage().provider();
                model = sub.finalMessage().model();
            }
            return new UsageEntry("tool:" + entry.msg().toolName(), provider, model, usage);
        }
    }

    private SessionCheckpoint completedCheckpoint(int turn, int handoffs) {
        SessionCheckpoint resumeFrom = config.resumeFrom();
        if (resumeFrom != null) {
            return resumeFrom
                    .withPhase(SessionCheckpoint.Phase.COMPLETED)
                    .withProgress(turn, handoffs, snapshotBreakdown());
        }
        return new SessionCheckpoint(
                logicalRunId,
                SessionCheckpoint.Phase.COMPLETED,
                turn,
                handoffs,
                snapshotBreakdown(),
                Map.of(),
                Map.of());
    }

    private AgentResponse executeLoop(List<Message> initialMessages, boolean skipInitialSteeringPoll) {
        Instant started = Instant.now();
        Duration runTimeout = agent.runTimeout();
        CancellationToken timeoutToken = (runTimeout != null && !runTimeout.isZero() && !runTimeout.isNegative())
                ? CancellationToken.withTimeout(runTimeout)
                : CancellationToken.none();
        if (timeoutToken != CancellationToken.none()) {
            timeoutToken.onCancel(() -> {
                timedOut.set(true);
                cancel.cancel();
            });
        }
        int maxHandoffs = agent.maxHandoffs();
        try (timeoutToken) {
            List<Message> pending = new ArrayList<>(initialMessages);
            boolean steeringAlreadyPolled = skipInitialSteeringPoll;
            Message.Assistant last = null;
            TurnOutcome lastOutcome = null;
            SessionCheckpoint resumeFrom = config.resumeFrom();
            int turn = resumeFrom != null ? resumeFrom.turn() : 0;
            int handoffs = resumeFrom != null ? resumeFrom.handoffs() : 0;
            if (resumeFrom != null && handoffs > maxHandoffs) {
                throw new JiException(JiException.Code.BUDGET_EXCEEDED, "Exceeded maxHandoffs (" + maxHandoffs + ")");
            }
            boolean resumeConsumed = false;
            boolean suspendedRun = false;

            while (true) {
                if (resumeFrom != null && !resumeConsumed) {
                    resumeConsumed = true;
                    ResumeOutcome resumed = resumePendingTools(resumeFrom, turn);
                    handoffs += resumed.handoffsDelta();
                    if (resumed.suspended()) {
                        suspendRun(resumed.suspendMetadata(), turn, handoffs, true);
                        suspendedRun = true;
                        last = lastAssistant(history);
                        break;
                    }
                    if (resumed.handoffApplied()) {
                        continue;
                    }
                    if (resumed.terminated()) {
                        last = lastAssistant(history);
                        break;
                    }
                }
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
                        cancel,
                        runContext);
                pending.clear();

                boolean pollSteeringThisTurn = !steeringAlreadyPolled;
                steeringAlreadyPolled = false;

                TurnTracker tracker = new TurnTracker();
                TurnOutcome outcome = null;
                try {
                    int handoffsAtTurn = handoffs;
                    outcome = Chain.execute(
                            interceptors,
                            AgentInterceptor::interceptTurn,
                            turnCall,
                            tc -> executeSingleTurn(tc, pollSteeringThisTurn, tracker, handoffsAtTurn));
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

                if (tracker.suspended) {
                    suspendRun(tracker.suspendMetadata, turn, handoffs, false);
                    suspendedRun = true;
                    break;
                }

                if (last == null || last.isError() || last.isRefusal() || outcome.action() == TurnOutcome.Action.END) {
                    break;
                }

                if (tracker.handoff != null) {
                    handoffs++;
                    if (handoffs > maxHandoffs) {
                        throw new JiException(
                                JiException.Code.BUDGET_EXCEEDED,
                                "Exceeded maxHandoffs (" + maxHandoffs + ") at tool " + tracker.handoff.toolName());
                    }
                    applyHandoff(tracker.handoff, handoffs);
                    pending.addAll(outcome.followUpMessages());
                    continue;
                }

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

            if (!suspendedRun && !terminalCheckpointWritten && config.resumeFrom() != null) {
                SessionCheckpoint.View view = session.history().checkpointView();
                SessionCheckpoint completed = completedCheckpoint(turn, handoffs);
                session.history()
                        .appendCheckpoint(view.leafId(), completed)
                        .orElseThrow(() -> new JiException(
                                JiException.Code.SESSION, "Completion checkpoint rejected: stale leaf"));
            }

            return new AgentResponse(
                    last,
                    newMessages,
                    session.history().snapshot(),
                    totalUsage.get(),
                    turn,
                    Duration.between(started, Instant.now()),
                    new AgentResponse.Metrics(firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors),
                    logicalRunId,
                    snapshotBreakdown(),
                    suspendedRun);
        } catch (JiException e) {
            JiException normalized = normalizeTimeout(e);
            throw normalized != null ? normalized : e;
        }
    }

    private TurnOutcome executeSingleTurn(TurnCall tc, boolean pollSteering, TurnTracker tracker, int handoffsAtTurn) {
        SessionState effState = tc.state();
        AtomicReference<ModelInfo> activeModelInfo =
                new AtomicReference<>(effState.model().info());
        List<Message.ToolResult> turnToolResults = new ArrayList<>();
        AtomicBoolean modelStarted = new AtomicBoolean();
        Message.Assistant turnReply = null;

        tracker.started = true;
        emit.accept(new AgentEvent.TurnStart(tc.turn()));
        try {
            if (!tc.pendingMessages().isEmpty()) commit(tc.pendingMessages(), true);
            if (pollSteering) {
                List<Message> steered = session.drainSteering();
                if (!steered.isEmpty()) commit(steered, true);
            }

            ToolCatalog.Catalog catalog = resolveCatalog(effState);
            ModelInvocation invocation = invokeModel(tc.turn(), effState, catalog, modelStarted, activeModelInfo);
            Message.Assistant reply = invocation.reply();
            catalog = invocation.catalog();
            turnReply = reply;
            tracker.reply = reply;
            recordUsage(mainSource(), reply.provider(), reply.model(), reply.usage());
            commitOne(reply, !modelStarted.get());

            List<Content.ToolCall> calls = reply.isError() ? List.of() : reply.toolCalls();
            tracker.hadToolCalls = !calls.isEmpty();
            if (!calls.isEmpty()) {
                if (cancel.isCancelled() || timedOut.get()) {
                    commitSkippedToolCalls(calls, turnToolResults);
                    checkAbortOrTimeout();
                }
                if (reply.stopReason() == StopReason.LENGTH) {
                    List<Message.ToolResult> truncated = failTruncatedToolCalls(calls);
                    turnToolResults.addAll(truncated);
                    commit(truncated, true);
                } else {
                    long toolT0 = System.nanoTime();
                    BatchCollector collector = new BatchCollector();
                    ToolBatch.BatchResult batch;
                    try {
                        batch = new ToolBatch(
                                        interceptors,
                                        session.id(),
                                        tc.turn(),
                                        catalog.modelTools(),
                                        catalog.callableTools(),
                                        cancel,
                                        session.signals(),
                                        runContext,
                                        emit,
                                        agent.executor(),
                                        Map.of())
                                .run(agent.toolExecutionMode(), calls, config.parentToolCallId(), entry -> {
                                    collector.onEntry(entry, turnToolResults);
                                });
                    } finally {
                        toolDurationMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - toolT0);
                    }
                    ToolBatch.BatchOutcome outcome = batch.outcome();
                    if (outcome instanceof ToolBatch.BatchOutcome.Failed failed) {
                        collector.flushHeldNormally();
                        throw failed.terminalError();
                    } else if (outcome instanceof ToolBatch.BatchOutcome.Handoff handoff) {
                        collector.flushHeldNormally();
                        tracker.handoff = handoff.transfer();
                    } else if (outcome instanceof ToolBatch.BatchOutcome.Terminated) {
                        if (session.history().supportsCheckpoint()) {
                            collector.sealTerminated(tc.turn(), handoffsAtTurn);
                            terminalCheckpointWritten = true;
                        } else {
                            collector.flushHeldNormally();
                        }
                        tracker.batchTerminated = true;
                    } else if (outcome instanceof ToolBatch.BatchOutcome.Suspended suspended) {
                        collector.flushHeldNormally();
                        tracker.suspended = true;
                        tracker.suspendMetadata = suspended.metadata();
                    } else {
                        collector.flushHeldNormally();
                    }
                }
            } else {
                checkAbortOrTimeout();
            }

            tracker.toolResults = List.copyOf(turnToolResults);
            return new TurnOutcome(
                    session.id(),
                    tc.turn(),
                    reply,
                    tracker.toolResults,
                    history,
                    totalUsage.get(),
                    cancel,
                    runContext,
                    TurnOutcome.Action.DEFAULT,
                    List.of());
        } catch (RuntimeException | Error error) {
            livePartial = null;
            JiException normalized = normalizeTimeout(error);
            if (turnReply == null) {
                boolean isAborted = cancel.isCancelled() && !timedOut.get() && budgetExceeded.get() == null;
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
                    totalUsage.get(),
                    cancel,
                    runContext,
                    TurnOutcome.Action.END,
                    List.of());
        }
    }

    private void recordUsage(String source, String provider, String modelId, Usage usage) {
        if (usage == null || usage.totalTokens() <= 0) return;
        totalUsage.accumulateAndGet(usage, Usage::plus);
        usageBreakdown
                .computeIfAbsent(new UsageKey(source, provider, modelId), ignored -> new AtomicReference<>(Usage.ZERO))
                .accumulateAndGet(usage, Usage::plus);
        UsageSink upstream = config.usageSink();
        if (upstream != null) upstream.record(source, provider, modelId, usage);
    }

    private void recordChildUsage(String source, String provider, String modelId, Usage usage) {
        if (usage == null || usage.totalTokens() <= 0) return;
        totalUsage.accumulateAndGet(usage, Usage::plus);
        usageBreakdown
                .computeIfAbsent(new UsageKey(source, provider, modelId), ignored -> new AtomicReference<>(Usage.ZERO))
                .accumulateAndGet(usage, Usage::plus);
        session.history().appendUsage(source, provider, modelId, usage);
        UsageSink upstream = config.usageSink();
        if (upstream != null) upstream.record(source, provider, modelId, usage);
        checkBudget();
    }

    private void checkBudget() {
        long max = agent.maxTotalTokens();
        if (max > 0 && totalUsage.get().totalTokens() >= max) {
            JiException exceeded =
                    new JiException(JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + max + ")");
            if (budgetExceeded.compareAndSet(null, exceeded)) cancel.cancel();
        }
    }

    private String mainSource() {
        return config.sourcePrefix().isEmpty() ? "model" : config.sourcePrefix();
    }

    private String compactionSource() {
        return config.sourcePrefix().isEmpty() ? "compaction" : config.sourcePrefix() + "/compaction";
    }

    private Map<UsageKey, Usage> snapshotBreakdown() {
        Map<UsageKey, Usage> snapshot = new HashMap<>();
        usageBreakdown.forEach((key, value) -> snapshot.put(key, value.get()));
        return Map.copyOf(snapshot);
    }

    private static String detailString(Compaction compaction, String key) {
        if (compaction == null || compaction.details() == null) return "";
        Object value = compaction.details().get(key);
        return value instanceof String s ? s : "";
    }

    private record ResumeOutcome(
            boolean suspended,
            Map<String, String> suspendMetadata,
            boolean handoffApplied,
            boolean terminated,
            int handoffsDelta) {}

    private ResumeOutcome resumePendingTools(SessionCheckpoint resumeFrom, int currentTurn) {
        List<Content.ToolCall> unpaired = session.history().checkpointView().unpairedToolCalls();
        if (unpaired.isEmpty()) return new ResumeOutcome(false, Map.of(), false, false, 0);
        ToolCatalog.Catalog catalog = resolveCatalog(session.state());
        List<Message.ToolResult> results = new ArrayList<>();
        BatchCollector collector = new BatchCollector();
        ToolBatch.BatchResult batch = new ToolBatch(
                        interceptors,
                        session.id(),
                        currentTurn,
                        catalog.modelTools(),
                        catalog.callableTools(),
                        cancel,
                        session.signals(),
                        runContext,
                        emit,
                        agent.executor(),
                        resumeFrom.approvalDecisions())
                .run(
                        agent.toolExecutionMode(),
                        unpaired,
                        config.parentToolCallId(),
                        entry -> collector.onEntry(entry, results));
        ToolBatch.BatchOutcome outcome = batch.outcome();
        int delta = 0;
        boolean handoffApplied = false;
        boolean terminated = false;
        boolean suspended = false;
        Map<String, String> suspendMetadata = Map.of();
        if (outcome instanceof ToolBatch.BatchOutcome.Failed failed) {
            collector.flushHeldNormally();
            throw failed.terminalError();
        } else if (outcome instanceof ToolBatch.BatchOutcome.Handoff handoff) {
            collector.flushHeldNormally();
            int next = resumeFrom.handoffs() + 1;
            if (next > agent.maxHandoffs()) {
                throw new JiException(
                        JiException.Code.BUDGET_EXCEEDED,
                        "Exceeded maxHandoffs (" + agent.maxHandoffs() + ") at tool "
                                + handoff.transfer().toolName());
            }
            applyHandoff(handoff.transfer(), next);
            delta = 1;
            handoffApplied = true;
        } else if (outcome instanceof ToolBatch.BatchOutcome.Terminated) {
            if (session.history().supportsCheckpoint()) {
                collector.sealTerminated(currentTurn, resumeFrom.handoffs());
                terminalCheckpointWritten = true;
            } else {
                collector.flushHeldNormally();
            }
            terminated = true;
        } else if (outcome instanceof ToolBatch.BatchOutcome.Suspended suspendedOutcome) {
            collector.flushHeldNormally();
            suspended = true;
            suspendMetadata = suspendedOutcome.metadata();
        } else {
            collector.flushHeldNormally();
        }
        return new ResumeOutcome(suspended, suspendMetadata, handoffApplied, terminated, delta);
    }

    private void suspendRun(Map<String, String> metadata, int turn, int handoffs, boolean retainResumeDecisions) {
        if (!session.history().supportsCheckpoint()) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Session does not support durable suspend");
        }
        SessionCheckpoint.View view = session.history().checkpointView();
        SessionCheckpoint checkpoint = new SessionCheckpoint(
                logicalRunId,
                SessionCheckpoint.Phase.SUSPENDED,
                turn,
                handoffs,
                snapshotBreakdown(),
                retainResumeDecisions ? retainedResumeDecisions() : Map.of(),
                metadata);
        session.history()
                .appendCheckpoint(view.leafId(), checkpoint)
                .orElseThrow(
                        () -> new JiException(JiException.Code.SESSION, "Suspend checkpoint rejected: stale leaf"));
    }

    private Map<String, Approval.Decision> retainedResumeDecisions() {
        SessionCheckpoint resumeFrom = config.resumeFrom();
        if (resumeFrom == null || resumeFrom.approvalDecisions().isEmpty()) return Map.of();
        Set<String> remaining = new HashSet<>();
        for (Content.ToolCall call : AgentSession.unpairedToolCalls(history)) remaining.add(call.id());
        Map<String, Approval.Decision> retained = new LinkedHashMap<>();
        resumeFrom.approvalDecisions().forEach((toolCallId, decision) -> {
            if (remaining.contains(toolCallId)) retained.put(toolCallId, decision);
        });
        return Map.copyOf(retained);
    }

    private void applyHandoff(Handoff.Transfer transfer, int count) {
        Agent from = this.agent;
        Agent to = transfer.target();
        this.agent = to;
        this.interceptors = mergeInterceptors(to, config);
        this.runPromptBase = null;
        this.runPromptOverride = null;
        session.switchAgent(to, transfer.agentKey(), transfer.inputFilter());
        this.history = new ArrayList<>(session.visibleHistory());
        emit.accept(new AgentEvent.Handoff(from, to, transfer.toolName(), transfer.reason(), count));
    }

    private static Message.Assistant lastAssistant(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.Assistant assistant) return assistant;
        }
        return null;
    }

    private void commitSkippedToolCalls(List<Content.ToolCall> calls, List<Message.ToolResult> out) {
        String parentId = config.parentToolCallId();
        String reason = abortReason();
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
        if (error instanceof JiException e && e.is(JiException.Code.ABORTED)) {
            if (timedOut.get()) {
                return new JiException(JiException.Code.TIMEOUT, "Run exceeded " + agent.runTimeout(), e);
            }
            JiException budget = budgetExceeded.get();
            if (budget != null) return budget;
        }
        return null;
    }

    private String abortReason() {
        if (timedOut.get()) return "Operation timed out";
        JiException budget = budgetExceeded.get();
        if (budget != null) return budget.getMessage();
        return "Operation aborted";
    }

    private ToolCatalog.Catalog resolveCatalog(SessionState cur) {
        return ToolCatalog.resolve(agent.tools(), config.extraTools(), cur.activeTools());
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

    private record ModelInvocation(Message.Assistant reply, ToolCatalog.Catalog catalog) {}

    private ModelInvocation invokeModel(
            int turn,
            SessionState state,
            ToolCatalog.Catalog initialCatalog,
            AtomicBoolean modelStarted,
            AtomicReference<ModelInfo> activeModelInfo) {
        List<AgentTool<?>> initialTools = initialCatalog.modelToolList();
        String initialPrompt = assembleSystemPrompt(state.systemPrompt(), initialTools);
        var req = new ChatModel.Request(
                state.model().info(),
                Prompt.of(initialPrompt, history, initialCatalog.declarations()),
                resolveTurnOptions(state.thinkingLevel()),
                session.id());
        var binding = new ModelCall.CompactionBinding(() -> session.history().snapshot(), (compReq, summarizer) -> {
            AtomicReference<Compaction> appliedCompaction = new AtomicReference<>();
            Optional<List<Message>> applied = session.history().compact(compReq, () -> {
                Compaction c = summarizer.get();
                if (c != null) appliedCompaction.set(c);
                return c;
            });
            Compaction compaction = appliedCompaction.get();
            if (compaction != null) {
                recordUsage(
                        compactionSource(),
                        detailString(compaction, "provider"),
                        detailString(compaction, "modelId"),
                        compaction.usage());
            }
            applied.ifPresent(compacted -> {
                history.clear();
                history.addAll(compacted);
            });
            return applied;
        });
        var call = new ModelCall(session.id(), turn, state.model(), req, initialTools, cancel, runContext, binding);
        AtomicReference<ToolCatalog.Catalog> finalCatalog = new AtomicReference<>(initialCatalog);

        Message.Assistant reply = Chain.execute(interceptors, AgentInterceptor::interceptModel, call, c -> {
            ChatModel.Request finalReq = c.request();
            ToolCatalog.Catalog turnCatalog = initialCatalog;
            if (!c.tools().equals(initialTools)) {
                turnCatalog = initialCatalog.withTurnTools(c.tools());
                finalCatalog.set(turnCatalog);
                if (Objects.equals(finalReq.prompt().systemPrompt(), initialPrompt)) {
                    String refreshedPrompt = assembleSystemPrompt(state.systemPrompt(), turnCatalog.modelToolList());
                    finalReq = finalReq.withPrompt(
                            Prompt.of(refreshedPrompt, finalReq.prompt().messages(), turnCatalog.declarations()));
                }
            }
            ModelInfo info = c.model().info();
            activeModelInfo.set(info);
            LivePartial partial = new LivePartial(info.provider(), info.id());
            livePartial = partial;
            if (modelStarted.compareAndSet(false, true)) {
                emit.accept(new AgentEvent.MessageStart(partial.snapshot()));
            }
            long modelT0 = System.nanoTime();
            try {
                return c.model().chat(finalReq, c.cancellation(), ev -> {
                    if (firstTokenMs < 0) {
                        firstTokenMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0);
                    }
                    partial.apply(ev);
                    emit.accept(new AgentEvent.MessageUpdate(ev));
                });
            } catch (RuntimeException | Error err) {
                throw err;
            } finally {
                modelDurationMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0);
                livePartial = null;
            }
        });
        return new ModelInvocation(reply, finalCatalog.get());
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
        JiException budget = budgetExceeded.get();
        if (budget != null) throw budget;
        if (cancel.isCancelled()) throw new JiException(JiException.Code.ABORTED, "Agent run aborted");
    }

    private void checkGuards(int turns) {
        checkAbortOrTimeout();
        if (agent.maxTurns() > 0 && turns >= agent.maxTurns()) {
            throw new JiException(JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTurns (" + agent.maxTurns() + ")");
        }
        if (agent.maxTotalTokens() > 0 && totalUsage.get().totalTokens() >= agent.maxTotalTokens()) {
            throw new JiException(
                    JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + agent.maxTotalTokens() + ")");
        }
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
