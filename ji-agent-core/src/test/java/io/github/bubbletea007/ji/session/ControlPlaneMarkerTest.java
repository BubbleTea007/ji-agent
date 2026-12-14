package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Handoff;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Control-plane markers from the 0.4.x design: {@code ji.handoff} must be written before the
 * {@code State} entry, and a terminating tool result must leave {@code ji.terminate} behind.
 */
class ControlPlaneMarkerTest {

    @Test
    void sessionLogPersistsHandoffAndTerminationAsCustomEntries() {
        SessionStore store = SessionStore.inMemory();
        SessionLog log =
                new SessionLog("log-1", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);

        assertThat(log.supportsCheckpoint()).isTrue();
        log.recordHandoff("agent-b", "transfer", "needs specialist", 3);
        log.recordTermination("call-7");

        List<SessionEntry> entries = store.load("log-1");
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0)).isInstanceOfSatisfying(SessionEntry.Custom.class, custom -> {
            assertThat(custom.customType()).isEqualTo("ji.handoff");
            assertThat(custom.data())
                    .containsEntry("count", 3)
                    .containsEntry("target", "agent-b")
                    .containsEntry("tool", "transfer");
        });
        assertThat(entries.get(1)).isInstanceOfSatisfying(SessionEntry.Custom.class, custom -> {
            assertThat(custom.customType()).isEqualTo("ji.terminate");
            assertThat(custom.data()).containsEntry("toolCallId", "call-7");
        });
    }

    @Test
    void handoffMarkerIsWrittenBeforeTheStateEntry() {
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
        int markerIndex = indexOfCustom(entries, "ji.handoff");
        int stateIndex = indexOfState(entries, "transfer");
        assertThat(markerIndex).isGreaterThanOrEqualTo(0);
        assertThat(stateIndex).isGreaterThan(markerIndex);
        assertThat(((SessionEntry.Custom) entries.get(markerIndex)).data())
                .containsEntry("count", 1)
                .containsEntry("target", "transfer");
    }

    @Test
    void terminatingToolResultWritesTerminateMarker() {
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
        }

        List<SessionEntry> entries = store.load("terminate-marker");
        int markerIndex = indexOfCustom(entries, "ji.terminate");
        assertThat(markerIndex).isGreaterThanOrEqualTo(0);
        assertThat(((SessionEntry.Custom) entries.get(markerIndex)).data()).containsEntry("toolCallId", "t1");
    }

    @Test
    void terminatingErrorWritesTerminateMarker() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueToolCall("t1", "finish", Map.of());
        Agent agent = Agent.builder(model)
                .tool(AgentTool.ofMap(
                        "finish",
                        "Finish the run",
                        Schema.object().optional("note", Schema.string("note")).build(),
                        (args, ctx) -> ToolResult.error("blocked").withTerminating(true)))
                .build();

        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("terminate-error-marker")) {
            session.run("go");
        }

        List<SessionEntry> entries = store.load("terminate-error-marker");
        int markerIndex = indexOfCustom(entries, "ji.terminate");
        assertThat(markerIndex).isGreaterThanOrEqualTo(0);
        assertThat(((SessionEntry.Custom) entries.get(markerIndex)).data()).containsEntry("toolCallId", "t1");
    }

    private static int indexOfCustom(List<SessionEntry> entries, String customType) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof SessionEntry.Custom custom && customType.equals(custom.customType())) {
                return i;
            }
        }
        return -1;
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
