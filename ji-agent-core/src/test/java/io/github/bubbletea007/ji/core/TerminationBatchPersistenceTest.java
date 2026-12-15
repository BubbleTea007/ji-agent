package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TerminationBatchPersistenceTest {

    @Test
    void hardTerminationSealsExecutedAndSkippedResultsBeforeCompletedCheckpoint() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueue(twoCalls());
        Agent agent = Agent.builder(model)
                .tool(hardTerminateTool())
                .tool(plainTool("normal", "normal result"))
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("hard-terminate")) {
            AgentResponse response = session.run("go");

            assertThat(response.isSuspended()).isFalse();
            assertThat(model.requests()).hasSize(1);
            assertThat(session.pendingExecution()).isEmpty();
            List<SessionEntry> entries = store.load("hard-terminate");
            assertThat(entries.getLast())
                    .isInstanceOfSatisfying(
                            SessionEntry.Checkpoint.class,
                            cp -> assertThat(cp.checkpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED));
            assertThat(entries.get(entries.size() - 2))
                    .isInstanceOfSatisfying(
                            SessionEntry.Message.class,
                            m -> assertThat(m.message())
                                    .isInstanceOfSatisfying(
                                            Message.ToolResult.class,
                                            tr -> assertThat(tr.toolCallId()).isEqualTo("c2")));
            assertThat(entries.get(entries.size() - 3))
                    .isInstanceOfSatisfying(
                            SessionEntry.Message.class,
                            m -> assertThat(m.message())
                                    .isInstanceOfSatisfying(
                                            Message.ToolResult.class,
                                            tr -> assertThat(tr.toolCallId()).isEqualTo("c1")));
            assertThat(entries)
                    .noneMatch(e -> e instanceof SessionEntry.Custom custom
                            && custom.customType().startsWith("ji."));
        }
    }

    @Test
    void softTerminationOfWholeBatchSealsAllResults() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueue(twoCalls());
        Agent agent = Agent.builder(model)
                .tool(softTerminateTool("c1", "done1"))
                .tool(softTerminateTool("c2", "done2"))
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("soft-terminate")) {
            session.run("go");
            assertThat(model.requests()).hasSize(1);
            assertThat(session.pendingExecution()).isEmpty();
            List<SessionEntry> entries = store.load("soft-terminate");
            assertThat(entries.getLast()).isInstanceOf(SessionEntry.Checkpoint.class);
            assertThat(entries.get(entries.size() - 2)).isInstanceOf(SessionEntry.Message.class);
            assertThat(entries.get(entries.size() - 3)).isInstanceOf(SessionEntry.Message.class);
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .extracting(m -> ((Message.ToolResult) m).toolCallId())
                    .containsExactly("c1", "c2");
        }
    }

    @Test
    void failedBatchFlushesHeldTerminationResultsBeforeThrowing() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueue(twoCalls());
        Agent agent = Agent.builder(model)
                .tool(softTerminateTool("c1", "first"))
                .tool(AgentTool.ofMap("c2", "Abort", Schema.emptyObject(), (args, ctx) -> {
                    throw new JiException(JiException.Code.ABORTED, "boom");
                }))
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("failed-batch")) {
            assertThatThrownBy(() -> session.run("go"))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));

            List<SessionEntry> entries = store.load("failed-batch");
            assertThat(entries).noneMatch(SessionEntry.Checkpoint.class::isInstance);
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .extracting(m -> ((Message.ToolResult) m).toolCallId())
                    .contains("c1", "c2");
            assertThat(session.pendingExecution().orElseThrow().phase())
                    .isEqualTo(AgentSession.PendingPhase.INTERRUPTED);
        }
    }

    private static Message.Assistant twoCalls() {
        return new Message.Assistant(
                List.of(Content.toolCall("c1", "c1", Map.of()), Content.toolCall("c2", "c2", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
    }

    private static AgentTool<?> hardTerminateTool() {
        return AgentTool.ofMap(
                "c1",
                "Hard terminate",
                Schema.emptyObject(),
                (args, ctx) -> ToolResult.error("stop").withEffect(new ToolResult.Effect.Terminate()));
    }

    private static AgentTool<?> softTerminateTool(String name, String text) {
        return AgentTool.ofMap(
                name, "Soft terminate", Schema.emptyObject(), (args, ctx) -> ToolResult.terminating(text));
    }

    private static AgentTool<?> plainTool(String name, String text) {
        return AgentTool.ofMap(name, "Plain", Schema.emptyObject(), (args, ctx) -> ToolResult.text(text));
    }
}
