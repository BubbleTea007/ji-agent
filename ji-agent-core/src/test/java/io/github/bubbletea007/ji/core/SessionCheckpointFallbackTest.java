package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionCheckpointFallbackTest {

    @Test
    void customHistoryFallbackKeepsPendingAndRecoverProgressInSync() {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "sys");
        SessionCheckpoint claimed = new SessionCheckpoint(
                "run-1",
                SessionCheckpoint.Phase.CLAIMED,
                2,
                0,
                Map.of(new UsageKey("model", "test", "m"), usage(5)),
                Map.of(),
                Map.of());
        Message.Assistant assistant = new Message.Assistant(
                List.of(Content.toolCall("c1", "read", Map.of("path", "a.txt"))),
                "test",
                "m",
                usage(6),
                StopReason.TOOL_USE,
                null);
        FallbackHistory history = new FallbackHistory(List.of(Message.user("go"), assistant), claimed, assistant);
        AgentSession session = agent.newSession("fallback", history, SessionState.fromAgent(agent));

        AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();

        assertThat(pending.phase()).isEqualTo(AgentSession.PendingPhase.INTERRUPTED);
        assertThat(pending.turn()).isEqualTo(3);
        assertThat(pending.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(11));

        // Lazy resume() performs pure validation without mutating history until complete() runs
        AgentStream lazy = session.resume();
        assertThat(history.appended).isNull();

        CancellationToken aborted = new CancellationToken();
        aborted.cancel();
        assertThatThrownBy(() -> lazy.cancellation(aborted).complete()).isInstanceOf(JiException.class);

        assertThat(history.appended).isNotNull();
        assertThat(history.appended.phase()).isEqualTo(SessionCheckpoint.Phase.CLAIMED);
        assertThat(history.appended.turn()).isEqualTo(3);
        assertThat(history.appended.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(11));

        assertThatThrownBy(() -> session.resume().cancellation(aborted).complete())
                .isInstanceOf(JiException.class);

        assertThat(history.appended.turn()).isEqualTo(3);
        assertThat(history.appended.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(11));
    }

    @Test
    void inMemoryUnpairedAssistantKeepsTurnAndUsageButRecoverFailsClosed() {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "sys");
        Message.Assistant assistant = new Message.Assistant(
                List.of(Content.toolCall("c1", "read", Map.of("path", "a.txt"))),
                "test",
                "m",
                usage(4),
                StopReason.TOOL_USE,
                null);
        AgentSession session = agent.newSession("in-memory", List.of(Message.user("go"), assistant));

        AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();

        assertThat(pending.phase()).isEqualTo(AgentSession.PendingPhase.INTERRUPTED);
        assertThat(pending.turn()).isEqualTo(1);
        assertThat(pending.runUsageByKey()).containsEntry(new UsageKey("model", "test", "m"), usage(4));
        assertThatThrownBy(session::resume)
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
    }

    private static Usage usage(long totalTokens) {
        return new Usage(0, 0, 0, 0, 0, totalTokens);
    }

    private static final class FallbackHistory implements AgentSession.History {
        private final List<Message> messages;
        private final SessionCheckpoint claimed;
        private final Message.Assistant assistant;
        private SessionCheckpoint appended;
        private String leafId = "leaf";
        private int version;

        private FallbackHistory(List<Message> messages, SessionCheckpoint claimed, Message.Assistant assistant) {
            this.messages = new ArrayList<>(messages);
            this.claimed = claimed;
            this.assistant = assistant;
        }

        @Override
        public List<Message> snapshot() {
            return List.copyOf(messages);
        }

        @Override
        public void append(Message message) {
            messages.add(message);
        }

        @Override
        public Optional<List<Message>> compact(Compaction compaction) {
            return Optional.of(List.copyOf(messages));
        }

        @Override
        public boolean supportsCheckpoint() {
            return true;
        }

        @Override
        public SessionCheckpoint.View checkpointView() {
            SessionCheckpoint.View base = SessionCheckpoint.View.fromMessages(messages);
            if (appended != null) {
                return new SessionCheckpoint.View(
                        leafId,
                        appended,
                        base.tailKind(),
                        false,
                        base.unpairedToolCalls(),
                        appended.turn(),
                        appended.handoffs(),
                        appended.runUsageByKey());
            }
            Map<UsageKey, Usage> usage = new java.util.LinkedHashMap<>(claimed.runUsageByKey());
            base.recoveredUsage().forEach((key, value) -> usage.merge(key, value, Usage::plus));
            return new SessionCheckpoint.View(
                    "leaf",
                    claimed,
                    base.tailKind(),
                    false,
                    base.unpairedToolCalls(),
                    claimed.turn() + base.recoveredTurn(),
                    claimed.handoffs(),
                    usage);
        }

        @Override
        public Optional<String> appendCheckpoint(
                String expectedLeafId, SessionCheckpoint checkpoint, List<Message.ToolResult> toolResults) {
            appended = checkpoint;
            leafId = "leaf-" + (++version);
            return Optional.of(leafId);
        }
    }
}
