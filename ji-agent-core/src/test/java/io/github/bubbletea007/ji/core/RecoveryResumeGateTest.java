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

class RecoveryResumeGateTest {

    @Test
    void inMemoryResumeContinuesTrailingUserAndPairedToolResultDirectly() {
        FauxChatModel userModel = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("answered");
        Agent userAgent = Agent.of(userModel);
        try (AgentSession session = userAgent.newSession("mem-user", List.of(Message.user("pending")))) {
            assertThatThrownBy(() -> session.run("double"))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.SESSION));
            assertThat(userModel.requests()).isEmpty();
            assertThat(session.resume().text()).isEqualTo("answered");
        }

        FauxChatModel toolModel = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("continued");
        Agent toolAgent = Agent.of(toolModel);
        Message.Assistant call = new Message.Assistant(
                List.of(Content.toolCall("c1", "read", Map.of())), "test", "m", Usage.ZERO, StopReason.TOOL_USE, null);
        try (AgentSession session = toolAgent.newSession(
                "mem-tool", List.of(Message.user("go"), call, Message.toolResult("c1", "read", "ok", false)))) {
            assertThat(session.pendingExecution().orElseThrow().phase())
                    .isEqualTo(AgentSession.PendingPhase.INTERRUPTED);
            assertThat(session.resume().text()).isEqualTo("continued");
        }
    }

    @Test
    void forkAndNavigateAtUserBoundaryResumeWithoutAppendingSecondUser() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueText("first")
                .enqueueText("forked")
                .enqueueText("navigated");
        Agent agent = Agent.of(model);
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession source = manager.open("gate-source")) {
            source.run("hello");
            String userEntryId = manager.entries("gate-source").stream()
                    .filter(e -> e instanceof SessionEntry.Message m && m.message() instanceof Message.User)
                    .map(SessionEntry::id)
                    .findFirst()
                    .orElseThrow();

            try (AgentSession forked = manager.fork(source, userEntryId, "gate-fork")) {
                assertThat(forked.resume().text()).isEqualTo("forked");
            }
            assertThat(manager.navigate(source, userEntryId)).isTrue();
            assertThat(source.resume().text()).isEqualTo("navigated");
            assertThat(model.requests()).hasSize(3);
        }
    }

    @Test
    void sealedToolResultResumeRequiresQueuedInputAndDrainsIt() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "finish", Map.of())
                .enqueueText("next");
        Agent agent = Agent.builder(model).tool(finishTool()).build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("sealed-queue")) {
            session.run("go");
            assertThat(session.pendingExecution()).isEmpty();
            int requestsBefore = model.requests().size();
            assertThatThrownBy(session::resume).isInstanceOf(IllegalStateException.class);
            assertThat(model.requests()).hasSize(requestsBefore);

            session.followUp("continue");
            assertThat(session.resume().text()).isEqualTo("next");
            assertThat(model.requests()).hasSize(requestsBefore + 1);
            assertThat(model.requests().getLast().prompt().messages().getLast())
                    .isInstanceOfSatisfying(
                            Message.User.class, user -> assertThat(user.text()).isEqualTo("continue"));
        }
    }

    @Test
    void sealedToolResultResumeDrainsSteeringFirst() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "finish", Map.of())
                .enqueueText("steered");
        Agent agent = Agent.builder(model).tool(finishTool()).build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("sealed-steer")) {
            session.run("go");
            session.steer("change");
            assertThat(session.resume().text()).isEqualTo("steered");
            assertThat(model.requests().getLast().prompt().messages().getLast())
                    .isInstanceOfSatisfying(
                            Message.User.class, user -> assertThat(user.text()).isEqualTo("change"));
            assertThat(session.hasQueuedMessages()).isFalse();
        }
    }

    @Test
    void emptyAndIdleRecoverAreRejectedWithoutWritingCheckpoints() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("done");
        Agent agent = Agent.of(model);
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession empty = manager.open("empty-recover")) {
            assertThatThrownBy(empty::recover)
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.SESSION));
            assertThat(store.load("empty-recover")).isEmpty();

            empty.run("go");
            int entries = manager.entries("empty-recover").size();
            assertThatThrownBy(empty::recover)
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.SESSION));
            assertThat(manager.entries("empty-recover")).hasSize(entries);
        }
    }

    @Test
    void unsealedPairedToolResultRecoversThroughCheckpoint() {
        SessionStore store = SessionStore.inMemory();
        store.append("tail-tool", entry("e1", null, Message.user("go")));
        store.append(
                "tail-tool",
                entry(
                        "e2",
                        "e1",
                        new Message.Assistant(
                                List.of(Content.toolCall("c1", "read", Map.of())),
                                "test",
                                "m",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null)));
        store.append("tail-tool", entry("e3", "e2", Message.toolResult("c1", "read", "ok", false)));
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("continued");
        Agent agent = Agent.of(model);
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("tail-tool")) {
            assertThat(session.pendingExecution().orElseThrow().phase())
                    .isEqualTo(AgentSession.PendingPhase.INTERRUPTED);
            assertThat(session.recover().complete().text()).isEqualTo("continued");
            assertThat(model.requests()).hasSize(1);
            assertThat(model.requests().getFirst().prompt().messages())
                    .filteredOn(Message.User.class::isInstance)
                    .extracting(m -> ((Message.User) m).text())
                    .containsExactly("go");
        }
    }

    @Test
    void resumeRejectsUnpairedToolCalls() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("never");
        Agent agent = Agent.of(model);
        try (AgentSession session = agent.newSession(
                "unpaired",
                List.of(
                        Message.user("go"),
                        new Message.Assistant(
                                List.of(Content.toolCall("c1", "read", Map.of())),
                                "test",
                                "m",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null)))) {
            assertThatThrownBy(session::resume)
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.SESSION));
            assertThat(model.requests()).isEmpty();
        }
    }

    private static SessionEntry entry(String id, String parent, Message message) {
        return new SessionEntry.Message(id, parent, null, message);
    }

    private static AgentTool<?> finishTool() {
        return AgentTool.ofMap("finish", "Finish", Schema.emptyObject(), (args, ctx) -> ToolResult.terminating("done"));
    }
}
