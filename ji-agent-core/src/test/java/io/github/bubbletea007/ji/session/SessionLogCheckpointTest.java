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
import io.github.bubbletea007.ji.core.RunRecovery;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.UsageKey;

import static org.assertj.core.api.Assertions.assertThat;

class SessionLogCheckpointTest {

    @Test
    void checkpointViewDerivesTailAndUnpairedCallsFromRawBranch() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));

        SessionCheckpoint.View view = log.checkpointView();
        assertThat(view.hasCheckpoint()).isFalse();
        assertThat(view.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.ASSISTANT);
        assertThat(view.unpairedToolCalls()).extracting(Content.ToolCall::id).containsExactly("c1");
        assertThat(view.leafId()).isNotBlank();
        assertThat(RunRecovery.state(view)).isEqualTo(RunRecovery.State.INTERRUPTED);

        log.append(Message.toolResult("c1", "read", "ok", false));
        SessionCheckpoint.View paired = log.checkpointView();
        assertThat(paired.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.TOOL_RESULT);
        assertThat(paired.unpairedToolCalls()).isEmpty();
        assertThat(paired.sealedByCompletedCheckpoint()).isFalse();
        assertThat(RunRecovery.state(paired)).isEqualTo(RunRecovery.State.INTERRUPTED);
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
        assertThat(view.unpairedToolCalls()).extracting(Content.ToolCall::id).containsExactly("c1");

        log.append(Message.toolResult("c1", "read", "result", false));
        SessionCheckpoint.View withResult = log.checkpointView();
        assertThat(withResult.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.TOOL_RESULT);
        assertThat(withResult.unpairedToolCalls()).isEmpty();
        assertThat(withResult.checkpoint()).isEqualTo(suspended);
    }

    @Test
    void conditionalBatchWritesToolResultsBeforeCheckpointTogether() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        String leaf = log.checkpointView().leafId();
        SessionCheckpoint suspended =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.SUSPENDED, 1, 0, Map.of(), Map.of(), Map.of());

        String lastId = log.appendCheckpoint(
                        leaf, suspended, List.of(Message.toolResult("c1", "read", "client result", false)))
                .orElseThrow();
        List<SessionEntry> entries = log.entries();
        assertThat(entries.get(entries.size() - 2))
                .isInstanceOfSatisfying(
                        SessionEntry.Message.class,
                        message -> assertThat(message.message()).isInstanceOf(Message.ToolResult.class));
        assertThat(entries.getLast()).isInstanceOf(SessionEntry.Checkpoint.class);
        assertThat(lastId).isEqualTo(entries.getLast().id());
        assertThat(log.checkpointView().sealedByCompletedCheckpoint()).isFalse();

        int size = log.entries().size();
        assertThat(log.appendCheckpoint(leaf, suspended, List.of(Message.toolResult("c2", "read", "stale", false))))
                .isEmpty();
        assertThat(log.entries()).hasSize(size);
    }

    @Test
    void appendCheckpointFlushesPendingHeaderBeforeConditionalBatch() {
        SessionStore store = SessionStore.inMemory();
        SessionHeader pending = SessionHeader.create("fresh-header", "/workspace", null);
        SessionLog log = new SessionLog(
                "fresh-header", store, new ReentrantLock(), pending, List.of(), List.of(), null, null, null);
        SessionCheckpoint checkpoint =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.COMPLETED, 0, 0, Map.of(), Map.of(), Map.of());

        log.appendCheckpoint(null, checkpoint, List.of(Message.toolResult("c1", "done", "ok", false)));

        assertThat(store.loadHeader("fresh-header")).isPresent();
        List<SessionEntry> entries = store.load("fresh-header");
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0)).isInstanceOf(SessionEntry.Message.class);
        assertThat(entries.get(1)).isInstanceOf(SessionEntry.Checkpoint.class);
    }

    @Test
    void completedCheckpointResetsRecoveredHandoffsForTheNextRun() {
        SessionLog log = log();
        log.append(Message.user("start"));
        String leaf = log.checkpointView().leafId();
        SessionCheckpoint claimed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.CLAIMED, 2, 3, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(leaf, claimed)).isPresent();
        assertThat(log.checkpointView().recoveredHandoffs()).isEqualTo(3);

        SessionCheckpoint completed = claimed.withPhase(SessionCheckpoint.Phase.COMPLETED);
        assertThat(log.appendCheckpoint(log.leafId(), completed)).isPresent();
        assertThat(log.checkpointView().recoveredHandoffs()).isZero();
        assertThat(log.checkpointView().checkpoint()).isEqualTo(completed);
    }

    @Test
    void completedCheckpointAfterToolResultSealsTheTail() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        log.append(Message.toolResult("c1", "read", "ok", false));
        SessionCheckpoint completed =
                new SessionCheckpoint("run-1", SessionCheckpoint.Phase.COMPLETED, 1, 0, Map.of(), Map.of(), Map.of());
        assertThat(log.appendCheckpoint(log.leafId(), completed)).isPresent();

        SessionCheckpoint.View view = log.checkpointView();
        assertThat(view.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.TOOL_RESULT);
        assertThat(view.sealedByCompletedCheckpoint()).isTrue();
        assertThat(RunRecovery.state(view)).isEqualTo(RunRecovery.State.IDLE);

        log.append(Message.user("next"));
        SessionCheckpoint.View next = log.checkpointView();
        assertThat(next.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.USER);
        assertThat(next.sealedByCompletedCheckpoint()).isFalse();
        assertThat(RunRecovery.state(next)).isEqualTo(RunRecovery.State.INTERRUPTED);
        assertThat(RunRecovery.resumeMode(next)).isEqualTo(RunRecovery.ResumeMode.DIRECT);
    }

    @Test
    void legacyControlCustomEntriesAreIgnoredByRecoveryFacts() {
        SessionLog log = log();
        log.append(Message.user("start"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, assistantWithCall("c1")));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id, parent, ts, "ji.handoff", JsonCodec.obj("count", 2, "target", "specialist")));
        log.appendEntry((id, parent, ts) ->
                new SessionEntry.Custom(id, parent, ts, "ji.terminate", JsonCodec.obj("toolCallId", "c1")));

        SessionCheckpoint.View view = log.checkpointView();
        assertThat(view.recoveredHandoffs()).isZero();
        assertThat(view.unpairedToolCalls()).extracting(Content.ToolCall::id).containsExactly("c1");
        assertThat(view.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.ASSISTANT);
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
    void fromMessagesDerivesTurnUsageTailAndUnpairedConsistently() {
        Message.Assistant assistant = assistantWithUsage("visible", 6);
        Message.Assistant withCall = assistantWithCall("c1");

        SessionCheckpoint.View simple =
                SessionCheckpoint.View.fromMessages(List.of(Message.system("sys"), Message.user("start"), assistant));
        SessionCheckpoint.View withCheckpoint =
                SessionCheckpoint.View.fromMessages(List.of(Message.user("go"), withCall));

        assertThat(simple.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.ASSISTANT);
        assertThat(simple.recoveredTurn()).isEqualTo(1);
        assertThat(simple.recoveredUsage()).containsEntry(new UsageKey("model", "test", "m"), usage(6));
        assertThat(simple.unpairedToolCalls()).isEmpty();
        assertThat(withCheckpoint.tailKind()).isEqualTo(SessionCheckpoint.View.TailKind.ASSISTANT);
        assertThat(withCheckpoint.unpairedToolCalls())
                .extracting(Content.ToolCall::id)
                .containsExactly("c1");
    }

    @Test
    void fromMessagesTruncatesProgressAtTheNearestUserMessage() {
        Message.Assistant before = assistantWithUsage("before", 1);
        Message.Assistant after = assistantWithUsage("after", 2);
        List<Message> messages =
                List.of(Message.user("start"), before, Message.user("[Conversation summary]\n...summary"), after);

        SessionCheckpoint.View view = SessionCheckpoint.View.fromMessages(messages);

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
