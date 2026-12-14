package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;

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
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentSession.PendingPhase;
import io.github.bubbletea007.ji.core.AgentSession.ResumeInput;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 0.4.x crash matrix (rows 1-9). Each test builds the exact tree a crash would leave behind and
 * asserts the recovery contract from {@code docs/v0.4-design.md}.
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

        AgentResponse response = session.recover().complete();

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
        assertThatThrownBy(session::recover).isInstanceOf(JiException.class).hasMessageContaining("submitActions");
    }

    @Test
    void row3ApprovedDecisionClaimsExecutesAndCompletes() {
        newSession("done");
        user("go");
        assistant("c1");
        suspend(checkpoint(SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of()));

        AgentResponse response = session.submitActions(
                        new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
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

        session.submitActions(
                        new ResumeInput(List.of(), Map.of("c1", Approval.Decision.deniedAndTerminate("not allowed"))))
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
                .isEqualTo(PendingPhase.CLAIMED);

        AgentResponse response = session.recover().complete();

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

        AgentResponse response = session.recover().complete();

        assertThat(response.text()).isEqualTo("final");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void row7CompletedCheckpointIsIdempotentlyRejected() {
        newSession();
        user("go");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));

        assertThat(session.pendingExecution()).isEmpty();
        assertThatThrownBy(session::recover).isInstanceOf(JiException.class).hasMessageContaining("completed");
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

        AgentResponse response = session.recover().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void dirtyCompletedCheckpointWithTerminationCompletesWithoutModelCall() {
        newSession();
        user("go");
        assistant("c1");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", Map.of("toolCallId", "c1")));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        session.recover().complete();

        assertThat(model.requests()).isEmpty();
        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
    }

    @Test
    void completedCheckpointWithNewUserRemainsOutOfScope() {
        newSession("done");
        user("go");
        log.appendCheckpoint(log.leafId(), checkpoint(SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of()));
        user("next");

        assertThat(session.pendingExecution()).isEmpty();
        assertThat(session.resume().text()).isEqualTo("done");
    }

    @Test
    void row8HandoffMarkerSurvivesWithoutStateEntry() {
        newSession("done");
        user("go");
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", io.github.bubbletea007.ji.ai.JsonCodec.obj("count", 1)));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        AgentResponse response = session.recover().complete();

        assertThat(response.text()).isEqualTo("done");
        assertThat(log.checkpointView().checkpoint()).isNotNull();
        assertThat(log.checkpointView().checkpoint().handoffs()).isEqualTo(1);
    }

    @Test
    void row9TerminateMarkerEndsWithoutModelCall() {
        newSession();
        user("go");
        assistant("c1");
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", Map.of("toolCallId", "c1")));

        assertThat(session.pendingExecution())
                .get()
                .extracting(AgentSession.PendingExecution::phase)
                .isEqualTo(PendingPhase.INTERRUPTED);

        session.recover().complete();

        assertThat(log.checkpointView().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        assertThat(model.requests()).isEmpty();
        assertThat(session.messages())
                .anyMatch(message -> message instanceof Message.ToolResult result && result.isError());
    }

    @Test
    void handoffCrashRecoversTargetAgentThroughSessionManager() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"));
        FauxChatModel specialistModel = new FauxChatModel(ModelInfo.of("test", "specialist"));
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent triage = Agent.of(triageModel, "Triage");
        SessionStore store = SessionStore.inMemory();
        SessionLog log = new SessionLog(
                "handoff-agent", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);
        log.append(Message.user("go"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id,
                parent,
                ts,
                "ji.handoff",
                io.github.bubbletea007.ji.ai.JsonCodec.obj("count", 1, "target", "specialist")));

        try (SessionManager manager = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, specialistModel))
                        .handoffAgent("specialist", specialist)
                        .build();
                AgentSession reopened = manager.open("handoff-agent")) {
            assertThat(reopened.agent()).isSameAs(specialist);
            assertThat(reopened.model()).isSameAs(specialistModel);
            assertThat(reopened.state().activeAgent()).isEqualTo("specialist");
            assertThat(log.checkpointView().recoveredHandoffs()).isEqualTo(1);
        }
    }

    private void newSession(String... replies) {
        model = new FauxChatModel(ModelInfo.of("test", "m"));
        for (String reply : replies) model.enqueueText(reply);
        Agent agent = Agent.builder(model).tool(readTool()).build();
        log = new SessionLog(
                "matrix", SessionStore.inMemory(), new ReentrantLock(), null, List.of(), List.of(), null, null, null);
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

    private void result(String toolCallId) {
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Message(id, parent, ts, Message.toolResult(toolCallId, "read", "content", false)));
    }

    private static SessionCheckpoint checkpoint(
            SessionCheckpoint.Phase phase, int turn, int handoffs, Map<String, Approval.Decision> decisions) {
        return new SessionCheckpoint("run-1", phase, turn, handoffs, Map.of(), decisions, Map.of());
    }

    private void suspend(SessionCheckpoint checkpoint) {
        assertThat(log.appendCheckpoint(log.leafId(), checkpoint)).isPresent();
    }

    private void claim(SessionCheckpoint checkpoint) {
        assertThat(log.appendCheckpoint(log.leafId(), checkpoint.withPhase(SessionCheckpoint.Phase.CLAIMED)))
                .isPresent();
    }
}
