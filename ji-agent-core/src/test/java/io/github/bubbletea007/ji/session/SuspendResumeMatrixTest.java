package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentSession.PendingPhase;
import io.github.bubbletea007.ji.core.AgentSession.ResumeInput;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.core.UsageKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 0.4.x crash matrix (rows 1-9 plus hardening/control-plane rows). Each test builds the exact tree
 * a crash would leave behind and asserts the recovery contract from
 * {@code docs/reference/internals/v0.4-recovery-rfc.md}.
 */
class SuspendResumeMatrixTest {
    private FauxChatModel model;
    private SessionLog log;
    private AgentSession session;

    @Test
    void row1InterruptedAssistantRecoversByExecutingPendingTools() {
        newSession("done");
        user("go");
        assistant("c1");

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(session.messages()).anyMatch(Message.ToolResult.class::isInstance);
    }

    @Test
    void row2SuspendedCheckpointRequiresSubmitActions() {
        newSession("done");
        user("go");
        assistant("c1");
        suspend(checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of()));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.SUSPENDED);
        assertThat(session.pendingExecution().orElseThrow().toolCalls())
                .extracting(AgentSession.PendingToolCall::toolCallId)
                .containsExactly("c1");
        assertThatThrownBy(session::resume).isInstanceOf(JiException.class).hasMessageContaining("resume(ResumeInput)");
    }

    @Test
    void row3ApprovedDecisionClaimsExecutesAndCompletes() {
        newSession("done");
        user("go");
        assistant("c1");
        suspend(checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of()));

        AgentResponse response = session.resume(new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                .complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(session.messages()).anyMatch(Message.ToolResult.class::isInstance);
    }

    @Test
    void row4TerminatingDenialCompletesWithoutExecutingTheTool() {
        newSession();
        user("go");
        assistant("c1");
        suspend(checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of()));

        session.resume(new ResumeInput(List.of(), Map.of("c1", Approval.Decision.deniedAndTerminate("not allowed"))))
                .complete();

        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result && result.isError());
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void row5AllResultsPresentResumesModelOnly() {
        newSession("done");
        user("go");
        assistant("c1");
        SessionCheckpoint suspended = checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of());
        suspend(suspended);
        claim(suspended);
        result("c1");

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void row6FinalAssistantAfterClaimCompletesWithoutModelCall() {
        newSession();
        user("go");
        assistant("c1");
        SessionCheckpoint suspended = checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of());
        suspend(suspended);
        claim(suspended);
        result("c1");
        finalAssistant("final");

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("final");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void row7CompletedCheckpointIsIdempotentlyRejected() {
        newSession();
        user("go");
        finalAssistant("done");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));

        assertThat(session.pendingExecution()).isEmpty();
        assertThatThrownBy(session::resume).isInstanceOf(JiException.class).hasMessageContaining("idle");
    }

    @Test
    void dirtyCompletedContinuationWithoutANewUserRecoversPostCheckpointAssistant() {
        newSession();
        user("go");
        assistantWithUsage("c1", 10);
        result("c1");
        log.appendCheckpoint(
                log.leafId(),
                checkpointWithUsage(
                        SessionCheckpoint.Phase.COMPLETED,
                        1,
                        0,
                        Map.of(new UsageKey("model", "test", "m"), usage(10))));
        assistantWithUsage("c2", 20);

        AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();

        assertThat(pending.phase()).isEqualTo(PendingPhase.INTERRUPTED);
        assertThat(pending.turn()).isEqualTo(1);
        assertThat(pending.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(20));

        CancellationToken aborted = new CancellationToken();
        aborted.cancel();
        assertThatThrownBy(() -> session.resume().cancellation(aborted).complete())
                .isInstanceOf(JiException.class);

        SessionCheckpoint recovered = latestCheckpoint();
        assertThat(recovered.phase()).isEqualTo(SessionCheckpoint.Phase.CLAIMED);
        assertThat(recovered.turn()).isEqualTo(1);
        assertThat(recovered.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(20));
    }

    @Test
    void dirtyCompletedCheckpointWithUnpairedToolRecovers() {
        newSession("done");
        user("go");
        assistant("c1");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void legacyTerminateMarkerIsIgnoredDuringRecovery() {
        newSession("recovered");
        user("go");
        assistant("c1");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Unknown(
                "custom", id, parent, ts, Map.of("customType", "ji.terminate", "toolCallId", "c1")));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("recovered");
        assertThat(model.requests()).hasSize(1);
        assertThat(session.messages()).anyMatch(Message.ToolResult.class::isInstance);
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void completedCheckpointWithNewUserRemainsOutOfScope() {
        newSession("done");
        user("go");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));
        user("next");

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);
        assertThat(session.resume().complete().text()).isEqualTo("done");
        assertThat(session.pendingExecution()).isEmpty();
    }

    @Test
    void legacyHandoffMarkerDoesNotRestoreAgentOrHandoffCount() {
        newSession("done");
        user("go");
        log.appendEntry((id, parent, ts) -> new SessionEntry.Unknown(
                "custom",
                id,
                parent,
                ts,
                io.github.bubbletea007.ji.ai.JsonCodec.obj("customType", "ji.handoff", "count", 1)));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().checkpoint()).isNotNull();
        assertThat(log.checkpointView().checkpoint().handoffs()).isZero();
    }

    @Test
    void legacyTerminateMarkerIsIgnoredOnUnpairedToolCall() {
        newSession("after");
        user("go");
        assistant("c1");
        log.appendEntry((id, parent, ts) -> new SessionEntry.Unknown(
                "custom", id, parent, ts, Map.of("customType", "ji.terminate", "toolCallId", "c1")));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("after");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(model.requests()).hasSize(1);
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c1")
                        && !result.isError());
    }

    @Test
    void persistedStateRestoresTargetAgentThroughSessionManager() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"));
        FauxChatModel specialistModel = new FauxChatModel(ModelInfo.of("test", "specialist"));
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent triage = Agent.of(triageModel, "Triage");
        SessionStore store = SessionStore.inMemory();
        SessionLog log = new SessionLog(
                "handoff-agent", store, new ReentrantLock(), null, null, List.of(), null, null, null, null);
        log.append(Message.user("go"));
        log.persistState(SessionState.fromAgent(specialist).withActiveAgent("specialist"));

        try (SessionManager manager = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, specialistModel))
                        .handoffAgent("specialist", specialist)
                        .build();
                AgentSession reopened = manager.open("handoff-agent")) {
            assertThat(reopened.agent()).isSameAs(specialist);
            assertThat(reopened.model()).isSameAs(specialistModel);
            assertThat(reopened.state().activeAgent()).isEqualTo("specialist");
        }
    }

    @Test
    void claimedCompactionCrashRecoversRawProgressAndTriggersMaxTurns() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        Agent agent = Agent.builder(faux).maxTurns(2).build();
        newSession(agent, faux);
        user("go");
        assistantWithUsage("c0", 1);
        claim(checkpointWithUsage(
                SessionCheckpoint.Phase.CLAIMED, 1, 0, Map.of(new UsageKey("model", "test", "m"), usage(1))));
        assistantWithUsage("c1", 4);
        compaction(2);
        usageRecord("tool:read", 3);

        AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
        assertThat(pending.phase()).isEqualTo(PendingPhase.INTERRUPTED);
        assertThat(pending.turn()).isEqualTo(2);
        assertThat(pending.runUsageByKey())
                .containsEntry(new UsageKey("model", "test", "m"), usage(5))
                .containsEntry(new UsageKey("compaction", "test", "m"), usage(2))
                .containsEntry(new UsageKey("tool:read", "test", "m"), usage(3));

        assertThatThrownBy(() -> session.resume().complete())
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.BUDGET_EXCEEDED));
        SessionCheckpoint recovered = latestCheckpoint();
        assertThat(recovered.turn()).isEqualTo(2);
        assertThat(recovered.runUsageByKey()).isEqualTo(pending.runUsageByKey());
    }

    @Test
    void claimedCompactionCrashRecoversRawProgressAndTriggersMaxTotalTokens() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        Agent agent = Agent.builder(faux).maxTotalTokens(9).build();
        newSession(agent, faux);
        user("go");
        assistantWithUsage("c0", 1);
        claim(checkpointWithUsage(
                SessionCheckpoint.Phase.CLAIMED, 1, 0, Map.of(new UsageKey("model", "test", "m"), usage(1))));
        assistantWithUsage("c1", 4);
        compaction(2);
        usageRecord("tool:read", 3);

        assertThatThrownBy(() -> session.resume().complete())
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.BUDGET_EXCEEDED));
    }

    @Test
    void claimedCrashRecoversHandoffsAndTriggersMaxHandoffs() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        Agent agent = Agent.builder(faux).maxHandoffs(0).build();
        newSession(agent, faux);
        user("go");
        claim(checkpoint(SessionCheckpoint.Phase.CLAIMED, 1, 1, Map.of()));

        assertThat(session.pendingExecution().orElseThrow().handoffs()).isEqualTo(1);
        assertThatThrownBy(() -> session.resume().complete())
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.BUDGET_EXCEEDED));
        assertThat(latestCheckpoint().handoffs()).isEqualTo(1);
    }

    @Test
    void claimedDoubleCrashDoesNotDoubleCountRecoveredProgress() {
        newSession();
        user("go");
        assistantWithUsage("c0", 1);
        claim(checkpointWithUsage(
                SessionCheckpoint.Phase.CLAIMED, 1, 0, Map.of(new UsageKey("model", "test", "m"), usage(1))));
        assistantWithUsage("c1", 4);
        compaction(2);
        usageRecord("tool:read", 3);

        CancellationToken aborted = new CancellationToken();
        aborted.cancel();
        assertThatThrownBy(() -> session.resume().cancellation(aborted).complete())
                .isInstanceOf(JiException.class);
        SessionCheckpoint first = latestCheckpoint();
        assertThat(first.turn()).isEqualTo(2);
        assertThat(first.runUsageByKey())
                .containsEntry(new UsageKey("model", "test", "m"), usage(5))
                .containsEntry(new UsageKey("compaction", "test", "m"), usage(2))
                .containsEntry(new UsageKey("tool:read", "test", "m"), usage(3));

        assertThatThrownBy(() -> session.resume().cancellation(aborted).complete())
                .isInstanceOf(JiException.class);
        SessionCheckpoint second = latestCheckpoint();
        assertThat(second.turn()).isEqualTo(2);
        assertThat(second.runUsageByKey()).isEqualTo(first.runUsageByKey());
        assertThat(session.pendingExecution().orElseThrow().runUsageByKey()).isEqualTo(first.runUsageByKey());
    }

    @Test
    void normalTerminatingRunClosesCheckpointAndAllowsNextRun() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        faux.enqueueToolCall("c1", "finish", Map.of());
        faux.enqueueText("next");
        Agent agent = Agent.builder(faux).tool(finishingTool()).build();
        newSession(agent, faux);

        AgentResponse first = session.run("go");

        assertThat(first.isSuspended()).isFalse();
        assertThat(session.pendingExecution()).isEmpty();
        assertThat(latestCheckpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);

        AgentResponse second = session.run("next");
        assertThat(second.text()).isEqualTo("next");
    }

    @Test
    void softTerminatingSiblingDoesNotSkipApprovedSuspension() {
        AtomicInteger reads = new AtomicInteger();
        Message.Assistant calls = new Message.Assistant(
                List.of(
                        Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                        Content.toolCall("c2", "finish", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        FauxChatModel faux =
                new FauxChatModel(ModelInfo.of("test", "m")).enqueue(calls).enqueueText("final");
        AgentTool<?> read = AgentTool.ofMap(
                "read",
                "Read a file",
                Schema.object().required("path", Schema.string("path")).build(),
                (args, ctx) -> {
                    reads.incrementAndGet();
                    return ToolResult.text("content");
                });
        Agent agent = Agent.builder(faux)
                .tool(read)
                .tool(finishingTool())
                .interceptor(Approval.durable().forTools("read").build())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();
        newSession(agent, faux);

        assertThat(session.run("go").isSuspended()).isTrue();
        assertThat(log.entries()).noneMatch(SessionEntry.Unknown.class::isInstance);

        AgentResponse response = session.resume(new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                .complete();

        assertThat(response.text()).isEqualTo("final");
        assertThat(reads).hasValue(1);
        assertThat(faux.requests()).hasSize(2);
        assertThat(session.pendingExecution()).isEmpty();
        assertThat(latestCheckpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c1")
                        && result.text().equals("content"))
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c2")
                        && result.text().equals("done"));
    }

    @Test
    void mixedBatchWithSoftTerminatingSiblingDoesNotWriteTerminationMarker() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        faux.enqueue(new Message.Assistant(
                List.of(
                        Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                        Content.toolCall("c2", "finish", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null));
        faux.enqueueText("next");
        Agent agent = Agent.builder(faux)
                .tool(readTool())
                .tool(finishingTool())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();
        newSession(agent, faux);

        AgentResponse response = session.run("go");

        assertThat(response.text()).isEqualTo("next");
        assertThat(log.entries())
                .noneMatch(SessionEntry.Unknown.class::isInstance)
                .noneMatch(SessionEntry.Checkpoint.class::isInstance);
        assertThat(session.pendingExecution()).isEmpty();
    }

    @Test
    void mixedBatchWithoutMarkerRecoversByCallingTheModel() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("recovered");
        Agent agent = Agent.builder(faux)
                .tool(readTool())
                .tool(finishingTool())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();
        newSession(agent, faux);
        user("go");
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(
                        List.of(
                                Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                                Content.toolCall("c2", "finish", Map.of())),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null)));
        result("c1");
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Message(id, parent, ts, Message.toolResult("c2", "finish", "done", false)));

        assertThat(log.checkpointView().sealedByCompletedCheckpoint()).isFalse();
        AgentResponse response = session.resume().complete();

        assertThat(response.text()).isEqualTo("recovered");
        assertThat(faux.requests()).hasSize(1);
        assertThat(session.pendingExecution()).isEmpty();
        assertThat(latestCheckpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void normalTerminatingRunOnNonCheckpointableStoreDoesNotLatchTermination() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        faux.enqueueToolCall("c1", "finish", Map.of());
        faux.enqueueText("next");
        Agent agent = Agent.builder(faux).tool(finishingTool()).build();
        SessionStore delegate = SessionStore.inMemory();
        SessionStore store = new SessionStore() {
            @Override
            public SessionData loadSession(String sessionId) {
                return delegate.loadSession(sessionId);
            }

            @Override
            public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
                delegate.appendAll(sessionId, entries);
            }

            @Override
            public void delete(String sessionId) {
                delegate.delete(sessionId);
            }

            @Override
            public Set<String> listIds() {
                return delegate.listIds();
            }
        };
        log = new SessionLog(
                "no-conditional", store, new ReentrantLock(), null, null, List.of(), null, null, null, null);
        session = agent.newSession("no-conditional", log, SessionState.fromAgent(agent));

        AgentResponse first = session.run("go");

        assertThat(first.isSuspended()).isFalse();
        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);
        assertThat(log.entries()).noneMatch(SessionEntry.Unknown.class::isInstance);
        assertThat(session.resume().complete().text()).isEqualTo("next");
        assertThat(session.pendingExecution()).isEmpty();
    }

    @Test
    void normalParallelTerminationOverridesSuspensionAndEmitsOneEndPerCall() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        faux.enqueue(new Message.Assistant(
                List.of(Content.toolCall("c1", "suspend", Map.of()), Content.toolCall("c2", "terminate", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null));
        List<AgentEvent> events = new ArrayList<>();
        Agent agent = Agent.builder(faux)
                .tool(suspendTool())
                .tool(terminateTool())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .onEvent(events::add)
                .build();
        newSession(agent, faux);

        AgentResponse response = session.run("go");

        assertThat(response.isSuspended()).isFalse();
        assertThat(session.pendingExecution()).isEmpty();
        assertThat(latestCheckpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(faux.requests()).hasSize(1);
        List<AgentEvent.ToolExecutionEnd> ends = events.stream()
                .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                .map(AgentEvent.ToolExecutionEnd.class::cast)
                .toList();
        assertThat(ends).hasSize(2);
        Map<String, ToolResult> byId = ends.stream()
                .collect(Collectors.toMap(end -> end.toolCall().id(), AgentEvent.ToolExecutionEnd::result));
        assertThat(byId.get("c1").text()).contains("Skipped after terminating tool result.");
        assertThat(byId.get("c2").text()).contains("stop");
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c1")
                        && result.isError())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c2")
                        && result.isError());
    }

    @Test
    void parallelTerminalErrorOverridesSuspensionAndPairsSibling() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        faux.enqueue(new Message.Assistant(
                List.of(Content.toolCall("c1", "suspend", Map.of()), Content.toolCall("c2", "abort", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null));
        Agent agent = Agent.builder(faux)
                .tool(suspendTool())
                .tool(abortTool())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();
        newSession(agent, faux);

        assertThatThrownBy(() -> session.run("go"))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c1")
                        && result.isError())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c2")
                        && result.isError());
    }

    @Test
    void resumedParallelTerminationOverridesSuspension() {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        Agent agent = Agent.builder(faux)
                .tool(suspendTool())
                .tool(terminateTool())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();
        newSession(agent, faux);
        user("go");
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(
                        List.of(
                                Content.toolCall("c1", "suspend", Map.of()),
                                Content.toolCall("c2", "terminate", Map.of())),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null)));
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of()));

        AgentResponse response = session.resume(ResumeInput.empty()).complete();

        assertThat(response.isSuspended()).isFalse();
        assertThat(session.pendingExecution()).isEmpty();
        assertThat(latestCheckpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(faux.requests()).isEmpty();
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c1")
                        && result.isError())
                .anyMatch(message -> message instanceof Message.ToolResult result
                        && result.toolCallId().equals("c2")
                        && result.isError());
    }

    private void assistantWithCalls(String toolName, String... ids) {
        List<Content> calls = new ArrayList<>(ids.length);
        for (String id : ids) {
            calls.add(Content.toolCall(id, toolName, Map.of("path", "a.txt")));
        }
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id, parent, ts, new Message.Assistant(calls, "test", "m", Usage.ZERO, StopReason.TOOL_USE, null)));
    }

    private static AgentTool<?> finishingTool() {
        return AgentTool.ofMap(
                "finish",
                "Finish the run",
                Schema.object().build(),
                (args, ctx) -> ToolResult.terminating("done", null));
    }

    private static AgentTool<?> suspendTool() {
        return AgentTool.ofMap(
                "suspend",
                "Suspend the run",
                Schema.object().build(),
                (args, ctx) -> ToolResult.suspended("waiting", Map.of("k", "v")));
    }

    private static AgentTool<?> terminateTool() {
        return AgentTool.ofMap(
                "terminate",
                "Terminate the run",
                Schema.object().build(),
                (args, ctx) -> ToolResult.error("stop").withEffect(new ToolResult.Effect.Terminate()));
    }

    private static AgentTool<?> abortTool() {
        return AgentTool.ofMap("abort", "Abort the run", Schema.object().build(), (args, ctx) -> {
            throw new JiException(JiException.Code.ABORTED, "abort");
        });
    }

    private void newSession(String... replies) {
        FauxChatModel faux = new FauxChatModel(ModelInfo.of("test", "m"));
        for (String reply : replies) faux.enqueueText(reply);
        Agent agent = Agent.builder(faux).tool(readTool()).build();
        newSession(agent, faux);
    }

    private void newSession(Agent agent, FauxChatModel faux) {
        model = faux;
        log = new SessionLog(
                "matrix", SessionStore.inMemory(), new ReentrantLock(), null, null, List.of(), null, null, null, null);
        session = agent.newSession("matrix", log, SessionState.fromAgent(agent));
    }

    private static AgentTool<?> readTool() {
        return AgentTool.ofMap(
                "read",
                "Read a file",
                Schema.object().required("path", Schema.string("path")).build(),
                (args, ctx) -> ToolResult.text("content"));
    }

    private void user(String text) {
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, Message.user(text)));
    }

    private void assistant(String toolCallId) {
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(
                        List.of(Content.toolCall(toolCallId, "read", Map.of("path", "a.txt"))),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null)));
    }

    private void finalAssistant(String text) {
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(List.of(Content.text(text)), "test", "m", Usage.ZERO, StopReason.STOP, null)));
    }

    private void assistantWithUsage(String toolCallId, long totalTokens) {
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(
                        List.of(Content.toolCall(toolCallId, "read", Map.of("path", "a.txt"))),
                        "test",
                        "m",
                        usage(totalTokens),
                        StopReason.TOOL_USE,
                        null)));
    }

    private void compaction(long totalTokens) {
        log.appendEntry((id, parent, ts) -> new SessionEntry.Compaction(
                id,
                parent,
                ts,
                "summary",
                null,
                0,
                usage(totalTokens),
                io.github.bubbletea007.ji.ai.JsonCodec.obj("provider", "test", "modelId", "m"),
                null));
    }

    private void usageRecord(String source, long totalTokens) {
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.UsageRecord(id, parent, ts, source, "test", "m", usage(totalTokens)));
    }

    private SessionCheckpoint latestCheckpoint() {
        List<SessionEntry> entries = log.entries();
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof SessionEntry.Checkpoint checkpoint) return checkpoint.checkpoint();
        }
        throw new AssertionError("No checkpoint");
    }

    private static Usage usage(long totalTokens) {
        return new Usage(0, 0, 0, 0, 0, totalTokens);
    }

    private void result(String toolCallId) {
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Message(id, parent, ts, Message.toolResult(toolCallId, "read", "content", false)));
    }

    private static SessionCheckpoint checkpoint(
            SessionCheckpoint.Phase phase, int turn, int handoffs, Map<String, Approval.Decision> decisions) {
        return new SessionCheckpoint("run-1", phase, turn, handoffs, Map.of(), decisions, Map.of());
    }

    private static SessionCheckpoint checkpointWithUsage(
            SessionCheckpoint.Phase phase, int turn, int handoffs, Map<UsageKey, Usage> usage) {
        return new SessionCheckpoint("run-1", phase, turn, handoffs, usage, Map.of(), Map.of());
    }

    private void suspend(SessionCheckpoint checkpoint) {
        assertThat(log.appendCheckpoint(log.leafId(), checkpoint)).isPresent();
    }

    private void claim(SessionCheckpoint checkpoint) {
        assertThat(log.appendCheckpoint(log.leafId(), checkpoint.withPhase(SessionCheckpoint.Phase.CLAIMED)))
                .isPresent();
    }
}
