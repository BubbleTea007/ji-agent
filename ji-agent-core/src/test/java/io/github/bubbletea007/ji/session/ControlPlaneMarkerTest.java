package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Handoff;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the single-checkpoint control plane: handoff persists State directly and terminating
 * batches seal results with a COMPLETED checkpoint without any {@code ji.*} custom markers.
 */
class ControlPlaneMarkerTest {

    @Test
    void handoffWritesStateWithoutCustomMarker() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"))
                .enqueueToolCall("h1", "transfer", Map.of("reason", "specialist"));
        FauxChatModel specialistModel = new FauxChatModel(ModelInfo.of("test", "specialist")).enqueueText("handled");
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage")
                .tool(Handoff.to("transfer", "Transfer", specialist))
                .build();

        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, specialistModel))
                        .handoffAgent("transfer", specialist)
                        .build();
                AgentSession session = manager.open("handoff-marker")) {
            assertThat(session.run("go").text()).isEqualTo("handled");
        }

        List<SessionEntry> entries = store.load("handoff-marker");
        assertThat(entries)
                .noneMatch(e -> e instanceof SessionEntry.Custom custom
                        && custom.customType().startsWith("ji."));
        int stateIndex = indexOfState(entries, "transfer");
        assertThat(stateIndex).isGreaterThanOrEqualTo(0);
    }

    @Test
    void terminatingToolResultSealsResultsWithCompletedCheckpoint() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueToolCall("t1", "finish", Map.of());
        Agent agent = Agent.builder(model)
                .tool(AgentTool.ofMap(
                        "finish",
                        "Finish the run",
                        Schema.object().optional("note", Schema.string("note")).build(),
                        (args, ctx) -> ToolResult.terminating("done", null)))
                .build();

        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("terminate-marker")) {
            session.run("go");
            assertThat(session.pendingExecution()).isEmpty();
        }

        List<SessionEntry> entries = store.load("terminate-marker");
        assertThat(entries)
                .noneMatch(e -> e instanceof SessionEntry.Custom custom
                        && custom.customType().startsWith("ji."));
        assertThat(entries.get(entries.size() - 2)).isInstanceOf(SessionEntry.Message.class);
        assertThat(entries.getLast()).isInstanceOfSatisfying(SessionEntry.Checkpoint.class, checkpoint -> {
            assertThat(checkpoint.checkpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        });
    }

    @Test
    void terminatingErrorSealsResultsWithCompletedCheckpoint() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueToolCall("t1", "finish", Map.of());
        Agent agent = Agent.builder(model)
                .tool(AgentTool.ofMap(
                        "finish",
                        "Finish the run",
                        Schema.object().optional("note", Schema.string("note")).build(),
                        (args, ctx) -> ToolResult.error("blocked").withEffect(new ToolResult.Effect.Terminate())))
                .build();

        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("terminate-error-marker")) {
            session.run("go");
        }

        List<SessionEntry> entries = store.load("terminate-error-marker");
        assertThat(entries)
                .noneMatch(e -> e instanceof SessionEntry.Custom custom
                        && custom.customType().startsWith("ji."));
        assertThat(entries.getLast()).isInstanceOfSatisfying(SessionEntry.Checkpoint.class, checkpoint -> {
            assertThat(checkpoint.checkpoint().phase()).isEqualTo(SessionCheckpoint.Phase.COMPLETED);
        });
    }

    private static int indexOfState(List<SessionEntry> entries, String activeAgent) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof SessionEntry.State state
                    && activeAgent.equals(state.state().activeAgent())) {
                return i;
            }
        }
        return -1;
    }
}
