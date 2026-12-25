package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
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
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
    record Config(
            ChatOptions options,
            RunPolicy policy,
            List<AgentTool<?>> extraTools,
            List<AgentInterceptor> extraInterceptors,
            List<Consumer<AgentEvent>> eventListeners,
            Map<RunContext.Key<?>, Object> initialContext,
            CancellationToken cancellation,
            String parentToolCallId,
            UsageReporter usageReporter,
            String sourcePrefix,
            SessionCheckpoint resumeFrom) {
        static final Config EMPTY =
                new Config(null, null, List.of(), List.of(), List.of(), Map.of(), null, null, null, "", null);

        Config {
            extraTools = extraTools == null ? List.of() : List.copyOf(extraTools);
            extraInterceptors = extraInterceptors == null ? List.of() : List.copyOf(extraInterceptors);
            eventListeners = eventListeners == null ? List.of() : List.copyOf(eventListeners);
            initialContext = initialContext == null ? Map.of() : Map.copyOf(initialContext);
            sourcePrefix = sourcePrefix == null ? "" : sourcePrefix;
        }

        Config withCancellation(CancellationToken updated) {
            return new Config(
                    options,
                    policy,
                    extraTools,
                    extraInterceptors,
                    eventListeners,
                    initialContext,
                    updated,
                    parentToolCallId,
                    usageReporter,
                    sourcePrefix,
                    resumeFrom);
        }

        Config withStructured(
                ChatOptions updatedOptions,
                List<AgentTool<?>> updatedTools,
                List<AgentInterceptor> updatedInterceptors) {
            return new Config(
                    updatedOptions,
                    policy,
                    updatedTools,
                    updatedInterceptors,
                    eventListeners,
                    initialContext,
                    cancellation,
                    parentToolCallId,
                    usageReporter,
                    sourcePrefix,
                    resumeFrom);
        }
    }

    private sealed interface BatchSettlement {
        record Normal() implements BatchSettlement {}

        record Suspended(Map<String, String> metadata) implements BatchSettlement {}

        record Terminated() implements BatchSettlement {}

        record Handoff(io.github.bubbletea007.ji.core.Handoff.Transfer transfer) implements BatchSettlement {}
    }

    private static final class TurnControl {
        boolean started;
        boolean hadToolCalls;
        BatchSettlement batch = new BatchSettlement.Normal();
        BatchCollector pendingTerminationCollector;
        int pendingTerminationTurn;
        int pendingTerminationHandoffs;
        Message.Assistant reply;
        List<Message.ToolResult> toolResults = List.of();
    }

    private Agent agent;
    private final AgentSession session;
    private final Config config;
    private final RunPolicy policy;
    private final Executor executor;
    private List<AgentInterceptor> interceptors;
    private final Consumer<Throwable> errorHandler;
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
    private final RunAccounting accounting;
    private final String logicalRunId;
    private boolean terminalCheckpointWritten;

    Run(AgentSession session, Config config) {
        this.agent = session.agent();
        this.session = session;
        this.config = config;
        this.policy = config.policy() != null ? config.policy() : agent.policy();
        this.executor = agent.executor();
        this.interceptors = mergeInterceptors(config, agent);
        this.thread = Thread.currentThread();
        this.cancel = CancellationToken.linked(config.cancellation());
        this.errorHandler = err -> session.agent().reportError(err);
        SessionCheckpoint resumeFrom = config.resumeFrom();
        this.logicalRunId = resumeFrom != null
                ? resumeFrom.logicalRunId()
                : UUID.randomUUID().toString();
        this.accounting = new RunAccounting(
                policy.maxTotalTokens(),
                cancel,
                session.history(),
                config.usageReporter(),
                config.sourcePrefix(),
                resumeFrom);
        this.runContext.putAllUnchecked(config.initialContext());
        AgentEvent.Listener downstream = AgentEvent.Listener.safe(session::emit, errorHandler);
        for (Consumer<AgentEvent> listener : config.eventListeners()) {
            downstream = downstream.andThen(AgentEvent.Listener.safe(listener, errorHandler));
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

    /**
     * Outer ring = run/session-scoped interceptors (never dropped across peer-to-peer Handoff).
     * Inner ring = active agent's blueprint interceptors (switched on Handoff).
     */
    private static List<AgentInterceptor> mergeInterceptors(Config cfg, Agent activeAgent) {
        return AgentInterceptor.flatten(cfg.extraInterceptors(), activeAgent.interceptors());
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
            RunCall runCall = new RunCall(meta(0), agent, inputMessages, initialPrompt, List.of());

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
            sealSuppressing(error);
            emit.accept(new AgentEvent.AgentFailed(error));
            throw error;
        }
    }

    private void sealSuppressing(Throwable primary) {
        try {
            accounting.seal();
        } catch (Throwable sealError) {
            if (sealError != primary) primary.addSuppressed(sealError);
            try {
                errorHandler.accept(sealError);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private CallMeta meta(int turn) {
        return new CallMeta(session.id(), turn, cancel, runContext, errorHandler);
    }

    private record UsageEntry(String source, String provider, String model, Usage usage) {}

    private final class BatchCollector {
        private final List<ToolBatch.Entry> held = new ArrayList<>();
        private boolean holding;

        void onEntry(ToolBatch.Entry entry, List<Message.ToolResult> out) {
            accounting.recordToolOutcome(entry.msg().isError());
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
                    accounting.recordUsage(
                            pending.source(), pending.provider(), pending.model(), pending.usage(), false);
                    usages.add(pending);
                }
            }
            accounting.drain();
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
                accounting.recordUsage(pending.source(), pending.provider(), pending.model(), pending.usage(), true);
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
                    .withProgress(turn, handoffs, accounting.snapshotBreakdown());
        }
        return new SessionCheckpoint(
                logicalRunId,
                SessionCheckpoint.Phase.COMPLETED,
                turn,
                handoffs,
                accounting.snapshotBreakdown(),
                Map.of(),
                Map.of());
    }

    private AgentResponse executeLoop(List<Message> initialMessages, boolean skipInitialSteeringPoll) {
        Instant started = Instant.now();
        Duration runTimeout = policy.runTimeout();
        CancellationToken timeoutToken = (runTimeout != null && !runTimeout.isZero() && !runTimeout.isNegative())
                ? CancellationToken.withTimeout(runTimeout)
                : CancellationToken.none();
        if (timeoutToken != CancellationToken.none()) {
            timeoutToken.onCancel(() -> {
                timedOut.set(true);
                cancel.cancel();
            });
        }
        int maxHandoffs = policy.maxHandoffs();
        try (timeoutToken) {
            try {
                List<Message> pending = new ArrayList<>(initialMessages);
                boolean steeringAlreadyPolled = skipInitialSteeringPoll;
                Message.Assistant last = null;
                TurnOutcome lastOutcome = null;
                SessionCheckpoint resumeFrom = config.resumeFrom();
                int turn = resumeFrom != null ? resumeFrom.turn() : 0;
                int handoffs = resumeFrom != null ? resumeFrom.handoffs() : 0;
                if (resumeFrom != null && handoffs > maxHandoffs) {
                    throw new JiException(
                            JiException.Code.BUDGET_EXCEEDED, "Exceeded maxHandoffs (" + maxHandoffs + ")");
                }
                boolean resumeConsumed = false;
                boolean suspendedRun = false;

                while (true) {
                    if (resumeFrom != null && !resumeConsumed) {
                        resumeConsumed = true;
                        List<Content.ToolCall> unpaired =
                                session.history().checkpointView().unpairedToolCalls();
                        if (!unpaired.isEmpty()) {
                            checkAbortOrTimeout();
                            ToolCatalog.Catalog catalog = resolveCatalog(session.state());
                            BatchSettlement resumed = executeToolBatch(
                                    turn,
                                    handoffs,
                                    catalog,
                                    unpaired,
                                    resumeFrom.approvalDecisions(),
                                    new ArrayList<>(),
                                    null);
                            if (resumed instanceof BatchSettlement.Suspended s) {
                                suspendRun(s.metadata(), turn, handoffs, true);
                                suspendedRun = true;
                                last = lastAssistant(history);
                                break;
                            }
                            if (resumed instanceof BatchSettlement.Handoff h) {
                                handoffs = advanceHandoff(h.transfer(), handoffs, maxHandoffs);
                                continue;
                            }
                            if (resumed instanceof BatchSettlement.Terminated) {
                                last = lastAssistant(history);
                                break;
                            }
                        }
                    }
                    checkGuards(turn);
                    int currentTurn = ++turn;

                    SessionState baseState = session.state();
                    if (runPromptOverride != null && Objects.equals(baseState.systemPrompt(), runPromptBase)) {
                        baseState = baseState.withSystemPrompt(runPromptOverride);
                    }

                    TurnCall turnCall = new TurnCall(
                            meta(currentTurn), baseState, List.copyOf(pending), Optional.ofNullable(lastOutcome));
                    pending.clear();

                    boolean pollSteeringThisTurn = !steeringAlreadyPolled;
                    steeringAlreadyPolled = false;

                    TurnControl control = new TurnControl();
                    TurnOutcome outcome = null;
                    try {
                        int handoffsAtTurn = handoffs;
                        outcome = Chain.execute(
                                interceptors,
                                AgentInterceptor::interceptTurn,
                                turnCall,
                                tc -> executeSingleTurn(tc, pollSteeringThisTurn, control, handoffsAtTurn));
                    } finally {
                        livePartial = null;
                        if (control.started) {
                            Message.Assistant endReply = outcome != null && outcome.assistant() != null
                                    ? outcome.assistant()
                                    : control.reply;
                            List<Message.ToolResult> endTools =
                                    outcome != null ? outcome.toolResults() : control.toolResults;
                            emit.accept(new AgentEvent.TurnEnd(currentTurn, endReply, endTools));
                        }
                    }

                    checkAbortOrTimeout();
                    lastOutcome = outcome;
                    last = outcome != null ? outcome.assistant() : null;

                    if (control.batch instanceof BatchSettlement.Suspended s) {
                        suspendRun(s.metadata(), turn, handoffs, false);
                        suspendedRun = true;
                        break;
                    }

                    if (last == null
                            || last.isError()
                            || last.isRefusal()
                            || outcome.action() == TurnOutcome.Action.END) {
                        break;
                    }

                    if (control.batch instanceof BatchSettlement.Handoff h) {
                        handoffs = advanceHandoff(h.transfer(), handoffs, maxHandoffs);
                        pending.addAll(outcome.followUpMessages());
                        continue;
                    }

                    if (control.batch instanceof BatchSettlement.Terminated) {
                        if (outcome.action() == TurnOutcome.Action.CONTINUE) {
                            if (control.pendingTerminationCollector != null) {
                                control.pendingTerminationCollector.flushHeldNormally();
                                control.pendingTerminationCollector = null;
                            }
                            terminalCheckpointWritten = false;
                            pending.addAll(outcome.followUpMessages());
                            continue;
                        }
                        if (control.pendingTerminationCollector != null) {
                            control.pendingTerminationCollector.sealTerminated(
                                    control.pendingTerminationTurn, control.pendingTerminationHandoffs);
                            control.pendingTerminationCollector = null;
                            terminalCheckpointWritten = true;
                        }
                        break;
                    }

                    List<Message> extraFollowUps = outcome.followUpMessages();
                    if (!control.hadToolCalls) {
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
                    accounting.seal();
                    SessionCheckpoint.View view = session.history().checkpointView();
                    SessionCheckpoint completed = completedCheckpoint(turn, handoffs);
                    session.history()
                            .appendCheckpoint(view.leafId(), completed)
                            .orElseThrow(() -> new JiException(
                                    JiException.Code.SESSION, "Completion checkpoint rejected: stale leaf"));
                }

                accounting.seal();
                return new AgentResponse(
                        last,
                        newMessages,
                        session.history().snapshot(),
                        accounting.totalUsage(),
                        turn,
                        Duration.between(started, Instant.now()),
                        accounting.metrics(),
                        logicalRunId,
                        accounting.snapshotBreakdown(),
                        suspendedRun);
            } catch (RuntimeException | Error e) {
                sealSuppressing(e);
                throw e;
            }
        } catch (JiException e) {
            JiException normalized = normalizeTimeout(e);
            throw normalized != null ? normalized : e;
        }
    }

    private TurnOutcome executeSingleTurn(TurnCall tc, boolean pollSteering, TurnControl control, int handoffsAtTurn) {
        SessionState effState = tc.state();
        AtomicReference<ModelInfo> activeModelInfo =
                new AtomicReference<>(effState.model().info());
        List<Message.ToolResult> turnToolResults = new ArrayList<>();
        AtomicBoolean modelStarted = new AtomicBoolean();
        Message.Assistant turnReply = null;

        control.started = true;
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
            control.reply = reply;
            accounting.recordUsage(mainSource(), reply.provider(), reply.model(), reply.usage(), false);
            commitOne(reply, !modelStarted.get());

            List<Content.ToolCall> calls = reply.isError() ? List.of() : reply.toolCalls();
            control.hadToolCalls = !calls.isEmpty();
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
                    control.batch = executeToolBatch(
                            tc.turn(), handoffsAtTurn, catalog, calls, Map.of(), turnToolResults, control);
                }
            } else {
                checkAbortOrTimeout();
            }

            control.toolResults = List.copyOf(turnToolResults);
            return new TurnOutcome(
                    reply,
                    control.toolResults,
                    history,
                    accounting.totalUsage(),
                    TurnOutcome.Action.DEFAULT,
                    List.of());
        } catch (RuntimeException | Error error) {
            livePartial = null;
            JiException normalized = normalizeTimeout(error);
            if (turnReply == null) {
                boolean isAborted = cancel.isCancelled() && !timedOut.get() && accounting.budgetExceeded() == null;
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
            control.reply = turnReply;
            control.toolResults = List.copyOf(turnToolResults);
            if (normalized != null) throw normalized;
            throw error;
        }
    }

    private BatchSettlement executeToolBatch(
            int turn,
            int handoffsAtTurn,
            ToolCatalog.Catalog catalog,
            List<Content.ToolCall> calls,
            Map<String, Approval.Decision> resumedDecisions,
            List<Message.ToolResult> outResults,
            TurnControl control) {
        long toolT0 = System.nanoTime();
        BatchCollector collector = new BatchCollector();
        ToolBatch.BatchResult batch;
        try {
            batch = new ToolBatch(
                            interceptors,
                            session.id(),
                            turn,
                            catalog.modelTools(),
                            catalog.callableTools(),
                            cancel,
                            runContext,
                            accounting.reporter(),
                            errorHandler,
                            emit,
                            executor,
                            resumedDecisions,
                            resumedDecisions.isEmpty() ? session::hasPendingSteering : () -> false)
                    .run(policy.toolExecutionMode(), calls, config.parentToolCallId(), entry -> {
                        collector.onEntry(entry, outResults);
                    });
        } finally {
            accounting.addToolDurationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - toolT0));
        }
        accounting.drain();
        ToolBatch.BatchOutcome outcome = batch.outcome();
        if (outcome instanceof ToolBatch.BatchOutcome.Failed failed) {
            collector.flushHeldNormally();
            throw failed.terminalError();
        }
        if (outcome instanceof ToolBatch.BatchOutcome.Handoff handoff) {
            collector.flushHeldNormally();
            return new BatchSettlement.Handoff(handoff.transfer());
        }
        if (outcome instanceof ToolBatch.BatchOutcome.Terminated) {
            if (session.history().supportsCheckpoint()) {
                if (control != null) {
                    control.pendingTerminationCollector = collector;
                    control.pendingTerminationTurn = turn;
                    control.pendingTerminationHandoffs = handoffsAtTurn;
                } else {
                    collector.sealTerminated(turn, handoffsAtTurn);
                    terminalCheckpointWritten = true;
                }
            } else {
                collector.flushHeldNormally();
            }
            return new BatchSettlement.Terminated();
        }
        if (outcome instanceof ToolBatch.BatchOutcome.Suspended suspended) {
            collector.flushHeldNormally();
            return new BatchSettlement.Suspended(suspended.metadata());
        }
        collector.flushHeldNormally();
        return new BatchSettlement.Normal();
    }

    private int advanceHandoff(Handoff.Transfer transfer, int currentHandoffs, int maxHandoffs) {
        int next = currentHandoffs + 1;
        if (next > maxHandoffs) {
            throw new JiException(
                    JiException.Code.BUDGET_EXCEEDED,
                    "Exceeded maxHandoffs (" + maxHandoffs + ") at tool " + transfer.toolName());
        }
        applyHandoff(transfer, next);
        return next;
    }

    private String mainSource() {
        return "model";
    }

    private String compactionSource() {
        return "compaction";
    }

    private static String detailString(Compaction compaction, String key) {
        if (compaction == null || compaction.details() == null) return "";
        Object value = compaction.details().get(key);
        return value instanceof String s ? s : "";
    }

    private void suspendRun(Map<String, String> metadata, int turn, int handoffs, boolean retainResumeDecisions) {
        if (!session.history().supportsCheckpoint()) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Session does not support durable suspend");
        }
        accounting.seal();
        SessionCheckpoint.View view = session.history().checkpointView();
        SessionCheckpoint checkpoint = new SessionCheckpoint(
                logicalRunId,
                SessionCheckpoint.Phase.SUSPENDED,
                turn,
                handoffs,
                accounting.snapshotBreakdown(),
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
        for (Content.ToolCall call : SessionCheckpoint.View.unpairedToolCalls(history)) remaining.add(call.id());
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
        this.interceptors = mergeInterceptors(config, to);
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
            accounting.recordToolOutcome(true);
            out.add(msg);
            commitOne(msg, true);
        }
    }

    private JiException normalizeTimeout(Throwable error) {
        if (error instanceof JiException e && e.is(JiException.Code.ABORTED)) {
            if (timedOut.get()) {
                return new JiException(JiException.Code.TIMEOUT, "Run exceeded " + policy.runTimeout(), e);
            }
            JiException budget = accounting.budgetExceeded();
            if (budget != null) return budget;
        }
        return null;
    }

    private String abortReason() {
        if (timedOut.get()) return "Operation timed out";
        JiException budget = accounting.budgetExceeded();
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

    private static String stripToolGuidelinesSection(String prompt) {
        if (prompt == null || prompt.isEmpty()) return "";
        int idx = prompt.lastIndexOf("\n\n# Tool Guidelines\n");
        if (idx >= 0) return prompt.substring(0, idx);
        return prompt.startsWith("# Tool Guidelines\n") ? "" : prompt;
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
            accounting.recordToolOutcome(true);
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
                accounting.recordUsage(
                        compactionSource(),
                        detailString(compaction, "provider"),
                        detailString(compaction, "modelId"),
                        compaction.usage(),
                        false);
            }
            return applied.map(compacted -> {
                List<Message> visible = session.filterHistory(compacted);
                history.clear();
                history.addAll(visible);
                return visible;
            });
        });
        var call = new ModelCall(meta(turn), state.model(), req, initialTools, binding);
        AtomicReference<ToolCatalog.Catalog> finalCatalog = new AtomicReference<>(initialCatalog);

        Message.Assistant reply = Chain.execute(interceptors, AgentInterceptor::interceptModel, call, c -> {
            ChatModel.Request finalReq = c.request();
            ToolCatalog.Catalog turnCatalog = initialCatalog;
            if (!c.tools().equals(initialTools)) {
                turnCatalog = initialCatalog.withTurnTools(c.tools());
                finalCatalog.set(turnCatalog);
                String curPrompt = finalReq.prompt().systemPrompt();
                String refreshedPrompt;
                if (Objects.equals(curPrompt, initialPrompt)) {
                    refreshedPrompt = assembleSystemPrompt(state.systemPrompt(), turnCatalog.modelToolList());
                } else {
                    String stripped = stripToolGuidelinesSection(curPrompt);
                    refreshedPrompt = assembleSystemPrompt(stripped, turnCatalog.modelToolList());
                }
                finalReq = finalReq.withPrompt(
                        Prompt.of(refreshedPrompt, finalReq.prompt().messages(), turnCatalog.declarations()));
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
                    accounting.recordFirstTokenIfUnset(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0));
                    partial.apply(ev);
                    emit.accept(new AgentEvent.MessageUpdate(ev));
                });
            } finally {
                accounting.addModelDurationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelT0));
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
        if (timedOut.get()) throw new JiException(JiException.Code.TIMEOUT, "Run exceeded " + policy.runTimeout());
        JiException budget = accounting.budgetExceeded();
        if (budget != null) throw budget;
        if (cancel.isCancelled()) throw new JiException(JiException.Code.ABORTED, "Agent run aborted");
    }

    private void checkGuards(int turns) {
        checkAbortOrTimeout();
        if (policy.maxTurns() > 0 && turns >= policy.maxTurns()) {
            throw new JiException(JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTurns (" + policy.maxTurns() + ")");
        }
        if (policy.maxTotalTokens() > 0 && accounting.totalUsage().totalTokens() >= policy.maxTotalTokens()) {
            throw new JiException(
                    JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + policy.maxTotalTokens() + ")");
        }
    }
}
