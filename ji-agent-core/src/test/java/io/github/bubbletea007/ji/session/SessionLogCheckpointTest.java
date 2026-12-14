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
import io.github.bubbletea007.ji.core.UsageKey;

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
    void terminationSurvivesSuspendedAndClaimedUntilCompleted() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", JsonCodec.obj("toolCallId", "c1")));
        assertThat(log.checkpointView().terminatedAfterAssistant()).isTrue();

        SessionCheckpoint suspended =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(log.leafId(), suspended)).isPresent();
        assertThat(log.checkpointView().terminatedAfterAssistant()).isTrue();

        SessionCheckpoint claimed = suspended.withPhase(SessionCheckpoint.Phase.CLAIMED);
        assertThat(log.appendCheckpoint(log.leafId(), claimed)).isPresent();
        assertThat(log.checkpointView().terminatedAfterAssistant()).isTrue();

        SessionCheckpoint completed = claimed.withPhase(SessionCheckpoint.Phase.COMPLETED);
        assertThat(log.appendCheckpoint(log.leafId(), completed)).isPresent();
        assertThat(log.checkpointView().terminatedAfterAssistant()).isFalse();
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

    @Test
    void checkpointViewRecoversRawProgressAcrossACompactionSummaryUser() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("first", 10)));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Compaction(
                id,
                parent,
                ts,
                "summary",
                null,
                0,
                usage(2),
                JsonCodec.obj("provider", "test", "modelId", "m"),
                null,
                false));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("second", 3)));

        SessionCheckpoint.View view = log.checkpointView();

        assertThat(view.recoveredTurn()).isEqualTo(2);
        assertThat(view.recoveredUsage().get(new UsageKey("model", "test", "m")).totalTokens())
                .isEqualTo(13);
        assertThat(view.recoveredUsage()
                        .get(new UsageKey("compaction", "test", "m"))
                        .totalTokens())
                .isEqualTo(2);
    }

    @Test
    void checkpointViewUsesCheckpointBaseAndKeepsUsageRemovedByCompaction() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("first", 5)));
        SessionCheckpoint claimed = new SessionCheckpoint(
                "run-1",
                SessionCheckpoint.Phase.CLAIMED,
                1,
                0,
                Map.of(new UsageKey("model", "test", "m"), usage(5)),
                Map.of(),
                Map.of());
        assertThat(log.appendCheckpoint(log.leafId(), claimed)).isPresent();

        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("removed", 4)));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Compaction(
                id,
                parent,
                ts,
                "summary",
                null,
                0,
                usage(2),
                JsonCodec.obj("provider", "test", "modelId", "m"),
                null,
                false));
        log.appendEntry(
                (id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, "tool:read", "test", "m", usage(3)));

        SessionCheckpoint.View view = log.checkpointView();

        assertThat(view.checkpoint()).isEqualTo(claimed);
        assertThat(view.messagesAfterCheckpoint()).noneMatch(Message.Assistant.class::isInstance);
        assertThat(view.recoveredTurn()).isEqualTo(2);
        assertThat(view.recoveredUsage())
                .containsEntry(new UsageKey("model", "test", "m"), usage(9))
                .containsEntry(new UsageKey("compaction", "test", "m"), usage(2))
                .containsEntry(new UsageKey("tool:read", "test", "m"), usage(3));
    }

    @Test
    void completedCheckpointRawProgressStartsAtTheNextRealUser() {
        SessionLog log = log();
        log.append(Message.user("old"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("old", 10)));
        SessionCheckpoint completed = new SessionCheckpoint(
                "run-old",
                SessionCheckpoint.Phase.COMPLETED,
                1,
                0,
                Map.of(new UsageKey("model", "test", "m"), usage(10)),
                Map.of(),
                Map.of());
        assertThat(log.appendCheckpoint(log.leafId(), completed)).isPresent();

        log.appendEntry(
                (id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, "idle", "test", "m", usage(7)));
        log.append(Message.user("next"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithUsage("next", 4)));
        log.appendEntry(
                (id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, "external", "test", "m", usage(3)));

        SessionCheckpoint.View view = log.checkpointView();

        assertThat(view.checkpoint()).isEqualTo(completed);
        assertThat(view.recoveredTurn()).isEqualTo(1);
        assertThat(view.recoveredUsage())
                .containsEntry(new UsageKey("model", "test", "m"), usage(4))
                .containsEntry(new UsageKey("external", "test", "m"), usage(3))
                .doesNotContainKey(new UsageKey("compaction", "test", "m"))
                .doesNotContainKey(new UsageKey("idle", "test", "m"));
    }

    @Test
    void branchSummaryUsageIsExcludedFromRecoveredUsage() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.BranchSummary(
                id, parent, ts, null, "branch summary", usage(7), JsonCodec.obj("provider", "test"), false));

        SessionCheckpoint.View view = log.checkpointView();

        assertThat(view.recoveredUsage()).isEmpty();
        assertThat(log.totalUsage().totalTokens()).isEqualTo(7);
    }

    @Test
    void convenienceViewDerivesTurnAndModelUsageFromVisibleMessages() {
        Message.Assistant assistant = assistantWithUsage("visible", 6);
        SessionCheckpoint claimed = new SessionCheckpoint(
                "run-1",
                SessionCheckpoint.Phase.CLAIMED,
                2,
                0,
                Map.of(new UsageKey("model", "test", "m"), usage(5)),
                Map.of(),
                Map.of());

        SessionCheckpoint.View withoutCheckpoint =
                new SessionCheckpoint.View("leaf", null, List.of(Message.user("start"), assistant), 0, false, false);
        SessionCheckpoint.View withCheckpoint =
                new SessionCheckpoint.View("leaf", claimed, List.of(assistant), 0, false, false);

        assertThat(withoutCheckpoint.recoveredTurn()).isEqualTo(1);
        assertThat(withoutCheckpoint.recoveredUsage()).containsEntry(new UsageKey("model", "test", "m"), usage(6));
        assertThat(withCheckpoint.recoveredTurn()).isEqualTo(3);
        assertThat(withCheckpoint.recoveredUsage()).containsEntry(new UsageKey("model", "test", "m"), usage(11));
    }

    @Test
    void convenienceViewTruncatesAtTheNearestProjectedUserMessage() {
        Message.Assistant before = assistantWithUsage("before", 1);
        Message.Assistant after = assistantWithUsage("after", 2);
        List<Message> projected =
                List.of(Message.user("start"), before, Message.user("[Conversation summary]\n..." + "summary"), after);

        SessionCheckpoint.View view = new SessionCheckpoint.View("leaf", null, projected, 0, false, false);

        assertThat(view.recoveredTurn()).isEqualTo(1);
        assertThat(view.recoveredUsage().values())
                .extracting(Usage::totalTokens)
                .containsExactly(2L);
    }

    private static Message.Assistant assistantWithUsage(String text, long totalTokens) {
        return new Message.Assistant(
                List.of(Content.text(text)), "test", "m", usage(totalTokens), StopReason.STOP, null);
    }

    private static Usage usage(long totalTokens) {
        return new Usage(0, 0, 0, 0, 0, totalTokens);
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
