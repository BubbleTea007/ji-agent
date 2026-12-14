package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionCheckpoint;

import static org.assertj.core.api.Assertions.assertThat;

class SessionLogCheckpointTest {

    @Test
    void checkpointViewDerivesPendingMessagesHandoffsAndTermination() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", JsonCodec.obj("count", 2, "target", "specialist")));
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", JsonCodec.obj("toolCallId", "c1")));

        SessionCheckpoint.View view = log.checkpointView();
        assertThat(view.hasCheckpoint()).isFalse();
        assertThat(view.messagesAfterCheckpoint()).hasSize(2);
        assertThat(view.recoveredHandoffs()).isEqualTo(2);
        assertThat(view.terminatedAfterAssistant()).isTrue();
        assertThat(view.leafId()).isNotBlank();
    }

    @Test
    void conditionalCheckpointAppendRejectsStaleLeafAndBecomesTheNewView() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));

        String leaf = log.checkpointView().leafId();
        SessionCheckpoint suspended =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(leaf, suspended)).isTrue();
        assertThat(log.appendCheckpoint(leaf, suspended)).isFalse();

        SessionCheckpoint.View view = log.checkpointView();
        assertThat(view.checkpoint()).isEqualTo(suspended);
        assertThat(view.leafId()).isNotEqualTo(leaf);
        assertThat(view.messagesAfterCheckpoint()).isEmpty();

        log.append(Message.toolResult("c1", "read", "result", false));
        SessionCheckpoint.View withResult = log.checkpointView();
        assertThat(withResult.messagesAfterCheckpoint()).singleElement().isInstanceOf(Message.ToolResult.class);
        assertThat(withResult.checkpoint()).isEqualTo(suspended);
    }

    @Test
    void conditionalBatchWritesClaimAndExternalResultsTogether() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        String leaf = log.checkpointView().leafId();
        SessionCheckpoint suspended =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of(), Map.of(), Map.of());

        assertThat(log.appendCheckpoint(
                        leaf, suspended, List.of(Message.toolResult("c1", "read", "client result", false))))
                .isTrue();
        assertThat(log.checkpointView().messagesAfterCheckpoint())
                .singleElement()
                .isInstanceOf(Message.ToolResult.class);

        int size = log.entries().size();
        assertThat(log.appendCheckpoint(leaf, suspended, List.of(Message.toolResult("c2", "read", "stale", false))))
                .isFalse();
        assertThat(log.entries()).hasSize(size);
    }

    @Test
    void completedCheckpointResetsRecoveredHandoffsForTheNextRun() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", JsonCodec.obj("count", 3, "target", "specialist")));
        assertThat(log.checkpointView().recoveredHandoffs()).isEqualTo(3);

        String leaf = log.checkpointView().leafId();
        SessionCheckpoint completed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.COMPLETED, 2, 3, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(leaf, completed)).isTrue();
        assertThat(log.checkpointView().recoveredHandoffs()).isZero();
        assertThat(log.checkpointView().checkpoint()).isEqualTo(completed);
    }

    private static SessionLog log() {
        return new SessionLog(
                "checkpoint-log",
                SessionStore.inMemory(),
                new ReentrantLock(),
                null,
                List.of(),
                List.of(),
                null,
                null,
                null);
    }

    private static Message.Assistant assistantWithCall(String toolCallId) {
        return new Message.Assistant(
                List.of(Content.toolCall(toolCallId, "read", Map.of("path", "a.txt"))),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
    }
}
