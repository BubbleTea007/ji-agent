package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession.PendingExecution;
import io.github.bubbletea007.ji.core.AgentSession.PendingPhase;
import io.github.bubbletea007.ji.core.AgentSession.PendingToolCall;
import io.github.bubbletea007.ji.core.AgentSession.ResumeInput;

/** Package-private durable checkpoint inspection and recovery orchestration for {@link AgentSession}. */
final class SessionRecovery {
    record PendingClaim(
            String expectedLeafId,
            SessionCheckpoint checkpoint,
            List<Message.ToolResult> results,
            String staleMessage) {
        void apply(AgentSession.History history) {
            appendCheckpoint(history, expectedLeafId, checkpoint, results, staleMessage);
        }
    }

    private SessionRecovery() {}

    static Optional<PendingExecution> pendingExecution(AgentSession.History history) {
        SessionCheckpoint.View view = history.checkpointView();
        RunRecovery.State state = RunRecovery.state(view);
        if (state == RunRecovery.State.IDLE) return Optional.empty();
        SessionCheckpoint checkpoint = view.checkpoint();
        if (state == RunRecovery.State.SUSPENDED) {
            SessionCheckpoint recovered = withRecoveredProgress(checkpoint, checkpoint.phase(), view);
            return Optional.of(new PendingExecution(
                    PendingPhase.SUSPENDED,
                    checkpoint.logicalRunId(),
                    view.leafId(),
                    recovered.turn(),
                    recovered.handoffs(),
                    recovered.runUsageByKey(),
                    pendingToolCalls(view.unpairedToolCalls()),
                    checkpoint.approvalDecisions()));
        }
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.CLAIMED) {
            SessionCheckpoint recovered = withRecoveredProgress(checkpoint, checkpoint.phase(), view);
            return Optional.of(new PendingExecution(
                    PendingPhase.INTERRUPTED,
                    checkpoint.logicalRunId(),
                    view.leafId(),
                    recovered.turn(),
                    recovered.handoffs(),
                    recovered.runUsageByKey(),
                    pendingToolCalls(view.unpairedToolCalls()),
                    checkpoint.approvalDecisions()));
        }
        return Optional.of(new PendingExecution(
                PendingPhase.INTERRUPTED,
                null,
                view.leafId(),
                view.recoveredTurn(),
                view.recoveredHandoffs(),
                view.recoveredUsage(),
                pendingToolCalls(view.unpairedToolCalls()),
                Map.of()));
    }

    static AgentStream resumeSuspended(AgentSession session, ResumeInput input) {
        AgentSession.History history = session.history();
        ensureCheckpointSupport(history);
        SessionCheckpoint.View view = history.checkpointView();
        if (RunRecovery.state(view) != RunRecovery.State.SUSPENDED) {
            throw new JiException(JiException.Code.SESSION, "No suspended checkpoint to resume with input");
        }
        SessionCheckpoint checkpoint = view.checkpoint();
        Map<String, Approval.Decision> merged = new LinkedHashMap<>(checkpoint.approvalDecisions());
        merged.putAll(input.decisions());
        List<Content.ToolCall> unpairedBefore = view.unpairedToolCalls();

        Set<String> pendingIds = new HashSet<>();
        for (Content.ToolCall call : unpairedBefore) pendingIds.add(call.id());
        List<Message.ToolResult> newResults = new ArrayList<>();
        Set<String> accepted = new HashSet<>();
        for (Message.ToolResult result : input.toolResults()) {
            if (!pendingIds.contains(result.toolCallId()) || !accepted.add(result.toolCallId())) continue;
            if (merged.get(result.toolCallId()) instanceof Approval.Decision.Denied) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Conflicting ResumeInput: toolCallId '" + result.toolCallId()
                                + "' has both a ToolResult and a Denied decision");
            }
            newResults.add(result);
        }
        Set<String> covered = new HashSet<>();
        for (Message.ToolResult result : newResults) covered.add(result.toolCallId());
        List<Content.ToolCall> remainingUnpaired = new ArrayList<>();
        for (Content.ToolCall call : unpairedBefore) {
            if (!covered.contains(call.id())) remainingUnpaired.add(call);
        }

        if (hasTerminatingDenial(remainingUnpaired, merged)) {
            List<Message.ToolResult> allResults = new ArrayList<>(newResults);
            allResults.addAll(denialSkippedResults(remainingUnpaired, merged));
            SessionCheckpoint completed = withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.COMPLETED, view)
                    .withDecisions(merged);
            PendingClaim claim = new PendingClaim(
                    view.leafId(), completed, allResults, "Checkpoint completion rejected: stale leaf");
            return terminalStream(session, completed, claim);
        }

        SessionCheckpoint claimed = withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.CLAIMED, view)
                .withDecisions(merged);
        PendingClaim claim =
                new PendingClaim(view.leafId(), claimed, newResults, "Checkpoint claim rejected: stale leaf");
        return continuationStream(session, claimed, claim);
    }

    static AgentStream resumeOrRecover(AgentSession session) {
        AgentSession.History history = session.history();
        SessionCheckpoint.View view = history.checkpointView();
        RunRecovery.State state = RunRecovery.state(view);
        if (state == RunRecovery.State.SUSPENDED) {
            throw new JiException(JiException.Code.SESSION, "Session is suspended; call resume(ResumeInput)");
        }
        if (state == RunRecovery.State.INTERRUPTED) {
            if (history.supportsCheckpoint()) {
                return claimInterrupted(session, history, view);
            }
            if (RunRecovery.resumeMode(view) == RunRecovery.ResumeMode.DIRECT) {
                return continueStream(session);
            }
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "This session's History does not support durable recovery");
        }
        // IDLE state: must have queued steering/follow-up messages (drained lazily on stream execution)
        if (RunRecovery.resumeMode(view) != RunRecovery.ResumeMode.DRAIN_QUEUED || !session.hasQueuedMessages()) {
            throw new JiException(JiException.Code.SESSION, "Session is idle with no queued messages to resume");
        }
        return continueStream(session);
    }

    private static AgentStream claimInterrupted(
            AgentSession session, AgentSession.History history, SessionCheckpoint.View view) {
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.COMPLETED) {
            checkpoint = null;
        }
        List<Content.ToolCall> unpaired = view.unpairedToolCalls();
        Map<String, Approval.Decision> decisions = checkpoint == null ? Map.of() : checkpoint.approvalDecisions();

        if (hasTerminatingDenial(unpaired, decisions)) {
            return completeTerminal(session, history, checkpoint, view, denialSkippedResults(unpaired, decisions));
        }
        if (unpaired.isEmpty() && view.tailKind() == SessionCheckpoint.View.TailKind.ASSISTANT) {
            return completeTerminal(session, history, checkpoint, view, List.of());
        }
        SessionCheckpoint active = checkpoint == null
                ? new SessionCheckpoint(
                        UUID.randomUUID().toString(),
                        SessionCheckpoint.Phase.CLAIMED,
                        view.recoveredTurn(),
                        view.recoveredHandoffs(),
                        view.recoveredUsage(),
                        Map.of(),
                        Map.of())
                : withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.CLAIMED, view);
        PendingClaim claim =
                new PendingClaim(view.leafId(), active, List.of(), "Checkpoint claim rejected: stale leaf");
        return continuationStream(session, active, claim);
    }

    private static AgentStream continueStream(AgentSession session) {
        AtomicBoolean consumed = new AtomicBoolean();
        return new AgentStream(
                () -> !session.activeToolNames().isEmpty(), session.agent().executor(), config -> {
                    if (!consumed.compareAndSet(false, true)) {
                        throw new JiException(JiException.Code.SESSION, "AgentStream already consumed");
                    }
                    return session.runWithConfig(config, null, false);
                });
    }

    static JiException pendingStateError(RunRecovery.State state) {
        if (state == RunRecovery.State.SUSPENDED) {
            return new JiException(
                    JiException.Code.SESSION, "Session has a pending checkpoint; use resume(ResumeInput)");
        }
        return new JiException(JiException.Code.SESSION, "Session has pending work; use resume()");
    }

    static JiException resumeRejected(SessionCheckpoint.View view) {
        RunRecovery.State state = RunRecovery.state(view);
        if (!view.hasConversation()) return new JiException(JiException.Code.SESSION, "No messages to continue from");
        if (state != RunRecovery.State.IDLE) return pendingStateError(state);
        return new JiException(JiException.Code.SESSION, "No queued messages to continue from");
    }

    private static String appendCheckpoint(
            AgentSession.History history,
            String leafId,
            SessionCheckpoint checkpoint,
            List<Message.ToolResult> results,
            String staleMessage) {
        try {
            return history.appendCheckpoint(leafId, checkpoint, results)
                    .orElseThrow(() -> new JiException(JiException.Code.SESSION, staleMessage));
        } catch (UnsupportedOperationException e) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "History does not support checkpoints", e);
        }
    }

    private static void ensureCheckpointSupport(AgentSession.History history) {
        if (!history.supportsCheckpoint()) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "This session's History does not support durable checkpoints");
        }
    }

    private static SessionCheckpoint withRecoveredProgress(
            SessionCheckpoint checkpoint, SessionCheckpoint.Phase phase, SessionCheckpoint.View view) {
        int turn = Math.max(checkpoint.turn(), view.recoveredTurn());
        int handoffs = Math.max(checkpoint.handoffs(), view.recoveredHandoffs());
        Map<UsageKey, Usage> usage =
                view.recoveredUsage().isEmpty() ? checkpoint.runUsageByKey() : view.recoveredUsage();
        return checkpoint.withPhase(phase).withProgress(turn, handoffs, usage);
    }

    private static List<PendingToolCall> pendingToolCalls(List<Content.ToolCall> calls) {
        List<PendingToolCall> out = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) out.add(new PendingToolCall(call.id(), call.name(), call.arguments()));
        return List.copyOf(out);
    }

    private static boolean hasTerminatingDenial(
            List<Content.ToolCall> unpaired, Map<String, Approval.Decision> decisions) {
        for (Content.ToolCall call : unpaired) {
            if (decisions.get(call.id()) instanceof Approval.Decision.Denied denied && denied.terminate()) {
                return true;
            }
        }
        return false;
    }

    private static List<Message.ToolResult> denialSkippedResults(
            List<Content.ToolCall> calls, Map<String, Approval.Decision> decisions) {
        List<Message.ToolResult> results = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) {
            Approval.Decision decision = decisions.get(call.id());
            String reason = decision instanceof Approval.Decision.Denied denied
                    ? denied.reason()
                    : "Skipped after terminating denial.";
            results.add(Message.toolResult(call.id(), call.name(), reason, true));
        }
        return results;
    }

    private static AgentStream completeTerminal(
            AgentSession session,
            AgentSession.History history,
            SessionCheckpoint checkpoint,
            SessionCheckpoint.View view,
            List<Message.ToolResult> terminalResults) {
        SessionCheckpoint completed = checkpoint == null
                ? new SessionCheckpoint(
                        UUID.randomUUID().toString(),
                        SessionCheckpoint.Phase.COMPLETED,
                        view.recoveredTurn(),
                        view.recoveredHandoffs(),
                        view.recoveredUsage(),
                        Map.of(),
                        Map.of())
                : withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.COMPLETED, view);
        PendingClaim claim = new PendingClaim(
                view.leafId(), completed, terminalResults, "Checkpoint completion rejected: stale leaf");
        return terminalStream(session, completed, claim);
    }

    private static AgentStream terminalStream(AgentSession session, SessionCheckpoint completed, PendingClaim claim) {
        AtomicBoolean consumed = new AtomicBoolean();
        return new AgentStream(() -> false, session.agent().executor(), config -> {
            if (!consumed.compareAndSet(false, true)) {
                throw new JiException(JiException.Code.SESSION, "AgentStream already consumed");
            }
            return session.withExclusiveAccess(() -> {
                Agent activeAgent = session.agent();
                java.util.function.Consumer<Throwable> errHandler = activeAgent::reportError;
                AgentEvent.Listener emit = AgentEvent.Listener.safe(session::emit, errHandler);
                for (java.util.function.Consumer<AgentEvent> listener : config.eventListeners()) {
                    emit = emit.andThen(AgentEvent.Listener.safe(listener, errHandler));
                }
                List<AgentInterceptor> interceptors =
                        AgentInterceptor.flatten(config.extraInterceptors(), activeAgent.interceptors());
                RunContext ctx = new RunContext();
                ctx.putAllUnchecked(config.initialContext());
                io.github.bubbletea007.ji.ai.CancellationToken cancel = config.cancellation() != null
                        ? config.cancellation()
                        : io.github.bubbletea007.ji.ai.CancellationToken.none();
                AgentInterceptor.RunCall runCall = new AgentInterceptor.RunCall(
                        new CallMeta(session.id(), completed.turn(), cancel, ctx, errHandler),
                        activeAgent,
                        List.of(),
                        session.systemPrompt(),
                        List.of());
                emit.accept(new AgentEvent.AgentStart(session.id()));
                try {
                    AgentEvent.Listener finalEmit = emit;
                    AgentResponse response = io.github.bubbletea007.ji.ai.Chain.execute(
                            interceptors, AgentInterceptor::interceptRun, runCall, c -> {
                                claim.apply(session.history());
                                for (Message.ToolResult tr : claim.results()) {
                                    finalEmit.accept(new AgentEvent.MessageStart(tr));
                                    finalEmit.accept(new AgentEvent.MessageEnd(tr));
                                }
                                return terminalResponse(session.history(), completed, claim.results());
                            });
                    emit.accept(new AgentEvent.AgentEnd(response));
                    return response;
                } catch (RuntimeException | Error error) {
                    emit.accept(new AgentEvent.AgentFailed(error));
                    throw error;
                }
            });
        });
    }

    private static AgentResponse terminalResponse(
            AgentSession.History history, SessionCheckpoint completed, List<Message.ToolResult> newMessages) {
        List<Message> messages = history.snapshot();
        Message.Assistant last = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.Assistant assistant) {
                last = assistant;
                break;
            }
        }
        List<Message> persisted = new ArrayList<>(newMessages);
        return new AgentResponse(
                last,
                persisted,
                messages,
                completed.totalRunUsage(),
                completed.turn(),
                Duration.ZERO,
                AgentResponse.Metrics.EMPTY,
                completed.logicalRunId(),
                completed.runUsageByKey(),
                false);
    }

    private static AgentStream continuationStream(
            AgentSession session, SessionCheckpoint checkpoint, PendingClaim claim) {
        AtomicBoolean consumed = new AtomicBoolean();
        return new AgentStream(
                        () -> !session.activeToolNames().isEmpty(),
                        session.agent().executor(),
                        config -> {
                            if (!consumed.compareAndSet(false, true)) {
                                throw new JiException(JiException.Code.SESSION, "AgentStream already consumed");
                            }
                            return session.runWithConfig(config, List.of(), false, claim);
                        })
                .resumeFrom(checkpoint);
    }
}
