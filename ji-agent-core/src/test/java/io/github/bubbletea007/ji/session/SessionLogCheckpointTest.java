package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThat(log.appendCheckpoint(leaf, suspended)).isPresent();
        assertThat(log.appendCheckpoint(leaf, suspended)).isEmpty();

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
                .isPresent();
        assertThat(log.checkpointView().messagesAfterCheckpoint())
                .singleElement()
                .isInstanceOf(Message.ToolResult.class);

        int size = log.entries().size();
        assertThat(log.appendCheckpoint(leaf, suspended, List.of(Message.toolResult("c2", "read", "stale", false))))
                .isEmpty();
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
        assertThat(log.appendCheckpoint(leaf, completed)).isPresent();
        assertThat(log.checkpointView().recoveredHandoffs()).isZero();
        assertThat(log.checkpointView().checkpoint()).isEqualTo(completed);
    }

    @Test
    void stateAndCheckpointAreAppendedInOneConditionalBatch() {
        SessionLog log = log();
        log.append(Message.user("start"));
        String leaf = log.checkpointView().leafId();
        SessionCheckpoint claimed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.CLAIMED, 1, 1, Map.of(), Map.of(), Map.of());
        SessionState.Snapshot snapshot =
                new SessionState.Snapshot("test", "m", ThinkingLevel.OFF, "prompt", null, "specialist");

        String lastId = log.appendCheckpoint(leaf, claimed, List.of(), snapshot).orElseThrow();

        List<SessionEntry> entries = log.entries();
        assertThat(entries.get(entries.size() - 2))
                .isInstanceOfSatisfying(
                        SessionEntry.State.class,
                        state -> assertThat(state.state().activeAgent()).isEqualTo("specialist"));
        assertThat(entries.getLast()).isInstanceOf(SessionEntry.Checkpoint.class);
        assertThat(log.checkpointView().leafId()).isEqualTo(lastId);
    }

    @Test
    void pendingHandoffSurvivesUserButStopsAtCheckpoint() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", JsonCodec.obj("count", 1, "target", "specialist")));
        log.append(Message.user("steering"));

        assertThat(log.checkpointView().handoffPending()).isTrue();
        assertThat(log.checkpointView().pendingHandoffTarget()).isEqualTo("specialist");
        assertThat(log.pendingHandoffTarget()).isEqualTo("specialist");

        String leaf = log.checkpointView().leafId();
        SessionCheckpoint completed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.COMPLETED, 1, 1, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(leaf, completed)).isPresent();
        log.append(Message.user("next"));

        assertThat(log.checkpointView().handoffPending()).isFalse();
        assertThat(log.checkpointView().pendingHandoffTarget()).isNull();
    }

    @Test
    void targetlessPendingHandoffIsStillPending() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry(
                (id, parent, ts) -> new SessionEntry.Custom(id, parent, ts, "ji.handoff", JsonCodec.obj("count", 1)));

        assertThat(log.checkpointView().handoffPending()).isTrue();
        assertThat(log.checkpointView().pendingHandoffTarget()).isNull();
        assertThatThrownBy(() -> new SessionCheckpoint.View("leaf", null, List.of(), 0, false, false, "specialist"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new SessionCheckpoint.View("leaf", null, List.of(), 0, false, true, null).handoffPending())
                .isTrue();
    }

    @Test
    void recoveredHandoffsTakeTheMaximumAcrossCheckpointAndMarker() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        String leaf = log.checkpointView().leafId();
        SessionCheckpoint claimed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.CLAIMED, 1, 1, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(leaf, claimed)).isPresent();
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", JsonCodec.obj("count", 2, "target", "specialist")));

        assertThat(log.checkpointView().recoveredHandoffs()).isEqualTo(2);
    }

    @Test
    void terminationAfterAssistantStopsAtAUserTurn() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", JsonCodec.obj("toolCallId", "c1")));
        assertThat(log.checkpointView().terminatedAfterAssistant()).isTrue();

        log.append(Message.user("next"));
        assertThat(log.checkpointView().terminatedAfterAssistant()).isFalse();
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
