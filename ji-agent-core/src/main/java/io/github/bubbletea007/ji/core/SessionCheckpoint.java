package io.github.bubbletea007.ji.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Core-level durable checkpoint value. {@code ji.session} persists it without field duplication
 * ({@code SessionEntry.Checkpoint} composes this record), and {@code AgentSession} reads it through
 * {@link AgentSession.History} so {@code ji.core} never depends on {@code ji.session}.
 */
public record SessionCheckpoint(
        String logicalRunId,
        Phase phase,
        int turn,
        int handoffs,
        Map<UsageKey, Usage> runUsageByKey,
        Map<String, Approval.Decision> approvalDecisions,
        Map<String, String> metadata) {

    public enum Phase {
        SUSPENDED,
        CLAIMED,
        COMPLETED
    }

    public SessionCheckpoint {
        if (logicalRunId == null || logicalRunId.isBlank()) {
            throw new IllegalArgumentException("logicalRunId must not be blank");
        }
        phase = Objects.requireNonNull(phase, "phase");
        if (turn < 0) throw new IllegalArgumentException("turn >= 0");
        if (handoffs < 0) throw new IllegalArgumentException("handoffs >= 0");
        runUsageByKey = runUsageByKey == null ? Map.of() : Map.copyOf(runUsageByKey);
        approvalDecisions = approvalDecisions == null ? Map.of() : Map.copyOf(approvalDecisions);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public SessionCheckpoint withPhase(Phase next) {
        return new SessionCheckpoint(logicalRunId, next, turn, handoffs, runUsageByKey, approvalDecisions, metadata);
    }

    public SessionCheckpoint withDecisions(Map<String, Approval.Decision> decisions) {
        return new SessionCheckpoint(logicalRunId, phase, turn, handoffs, runUsageByKey, decisions, metadata);
    }

    public SessionCheckpoint withProgress(int nextTurn, int nextHandoffs, Map<UsageKey, Usage> usage) {
        return new SessionCheckpoint(logicalRunId, phase, nextTurn, nextHandoffs, usage, approvalDecisions, metadata);
    }

    /** Sum of the per-(source, provider, model) usage lines. */
    public Usage totalRunUsage() {
        Usage total = Usage.ZERO;
        for (Usage usage : runUsageByKey.values()) {
            if (usage != null) total = total.plus(usage);
        }
        return total;
    }

    /**
     * Single-lock snapshot of everything recovery needs: the current leaf, the latest checkpoint,
     * the projected messages after it, the effective handoff count, whether a tool termination
     * marker exists after the last assistant, and the pending handoff target if one is unresolved.
     * A {@code SUSPENDED} / {@code CLAIMED} checkpoint does not close an unresolved
     * {@code ji.terminate}; only a {@code COMPLETED} checkpoint (or a later User/Assistant turn)
     * does.
     *
     * <p>{@code recoveredTurn} and {@code recoveredUsage} describe the <em>active logical-run
     * interval</em>:
     *
     * <ul>
     *   <li>with an active {@code SUSPENDED} / {@code CLAIMED} checkpoint, the interval is
     *       {@code (latestCheckpoint, leaf]};
     *   <li>with a {@code COMPLETED} checkpoint, the interval is
     *       {@code (latest real user message, leaf]} when a real user message follows it, otherwise
     *       {@code (latestCheckpoint, leaf]};
     *   <li>with no checkpoint ({@code null}), the interval is
     *       {@code (latest real user message, leaf]}, or the whole branch when no real user message
     *       exists.
     * </ul>
     *
     * <p>The interval covers raw {@code Message.Assistant} turns (source {@code model}),
     * {@code Compaction} entries (source {@code compaction}), and {@code UsageRecord} entries
     * (their original source), including records appended externally through
     * {@code SessionManager.compact} / {@code SessionManager.appendUsage} while a
     * {@code SUSPENDED} / {@code CLAIMED} session is idle. When a dirty {@code COMPLETED}
     * continuation has no following real user message, records appended after the checkpoint are
     * part of the same suffix and cannot be distinguished from continuation work without
     * provenance. It deliberately excludes {@code BranchSummary.usage}, which is tree-navigation
     * cost accounted for by {@code SessionManager.totalUsage()}.
     *
     * <p>{@code messagesAfterCheckpoint} remains the projected message list. It may omit
     * assistants removed by a compaction and it cannot carry compaction / usage-record entries.
     * The canonical nine-argument constructor is the lossless raw path used by
     * {@code SessionLog}.
     */
    public record View(
            String leafId,
            SessionCheckpoint checkpoint,
            List<Message> messagesAfterCheckpoint,
            int recoveredHandoffs,
            boolean terminatedAfterAssistant,
            boolean handoffPending,
            String pendingHandoffTarget,
            int recoveredTurn,
            Map<UsageKey, Usage> recoveredUsage) {
        public View {
            messagesAfterCheckpoint =
                    messagesAfterCheckpoint == null ? List.of() : List.copyOf(messagesAfterCheckpoint);
            if (recoveredHandoffs < 0) throw new IllegalArgumentException("recoveredHandoffs >= 0");
            if (recoveredTurn < 0) throw new IllegalArgumentException("recoveredTurn >= 0");
            recoveredUsage = recoveredUsage == null ? Map.of() : Map.copyOf(recoveredUsage);
            pendingHandoffTarget =
                    pendingHandoffTarget == null || pendingHandoffTarget.isBlank() ? null : pendingHandoffTarget;
            if (pendingHandoffTarget != null && !handoffPending) {
                throw new IllegalArgumentException("pendingHandoffTarget requires handoffPending=true");
            }
        }

        /**
         * Best-effort compatibility view that derives turn and model usage from the supplied
         * projected messages.
         *
         * <p>This constructor can recover only visible, uncompacted {@link Message.Assistant}
         * turns and their {@code model} usage. It cannot see assistants removed by compaction, nor
         * {@code Compaction} / {@code UsageRecord} usage. It also cannot distinguish a real
         * {@link Message.User} from a synthetic user message projected from a
         * {@code Compaction}, {@code BranchSummary}, or {@code CustomMessage}; the
         * {@code null} / {@code COMPLETED} fallback therefore truncates at the nearest any
         * user message and may undercount. Histories that need lossless recovery must use the
         * nine-argument canonical constructor (as {@code SessionLog} does).
         */
        public View(
                String leafId,
                SessionCheckpoint checkpoint,
                List<Message> messagesAfterCheckpoint,
                int recoveredHandoffs,
                boolean terminatedAfterAssistant,
                boolean handoffPending,
                String pendingHandoffTarget) {
            this(
                    leafId,
                    checkpoint,
                    messagesAfterCheckpoint,
                    recoveredHandoffs,
                    terminatedAfterAssistant,
                    handoffPending,
                    pendingHandoffTarget,
                    fallbackTurn(checkpoint, messagesAfterCheckpoint),
                    fallbackUsage(checkpoint, messagesAfterCheckpoint));
        }

        /** Best-effort compatibility view without a resolved pending handoff target. */
        public View(
                String leafId,
                SessionCheckpoint checkpoint,
                List<Message> messagesAfterCheckpoint,
                int recoveredHandoffs,
                boolean terminatedAfterAssistant,
                boolean handoffPending) {
            this(
                    leafId,
                    checkpoint,
                    messagesAfterCheckpoint,
                    recoveredHandoffs,
                    terminatedAfterAssistant,
                    handoffPending,
                    null);
        }

        private static int fallbackTurn(SessionCheckpoint checkpoint, List<Message> messages) {
            if (checkpoint != null && checkpoint.phase() != Phase.COMPLETED) {
                return checkpoint.turn() + countAssistants(messages, true);
            }
            return countAssistants(messages, false);
        }

        private static Map<UsageKey, Usage> fallbackUsage(SessionCheckpoint checkpoint, List<Message> messages) {
            Map<UsageKey, Usage> usage = new LinkedHashMap<>();
            boolean activeCheckpoint = checkpoint != null && checkpoint.phase() != Phase.COMPLETED;
            if (activeCheckpoint) {
                usage.putAll(checkpoint.runUsageByKey());
                addAssistantUsage(usage, messages, true);
            } else {
                addAssistantUsage(usage, messages, false);
            }
            return usage.isEmpty() ? Map.of() : usage;
        }

        private static int countAssistants(List<Message> messages, boolean allMessages) {
            if (messages == null) return 0;
            int count = 0;
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message message = messages.get(i);
                if (!allMessages && message instanceof Message.User) break;
                if (message instanceof Message.Assistant) count++;
            }
            return count;
        }

        private static void addAssistantUsage(Map<UsageKey, Usage> usage, List<Message> messages, boolean allMessages) {
            if (messages == null) return;
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message message = messages.get(i);
                if (!allMessages && message instanceof Message.User) break;
                if (message instanceof Message.Assistant assistant) {
                    addUsage(usage, "model", assistant.provider(), assistant.model(), assistant.usage());
                }
            }
        }

        private static void addUsage(
                Map<UsageKey, Usage> usage, String source, String provider, String modelId, Usage value) {
            if (value == null || value.totalTokens() <= 0) return;
            usage.merge(new UsageKey(source, provider, modelId), value, Usage::plus);
        }

        public boolean hasCheckpoint() {
            return checkpoint != null;
        }

        public Phase phase() {
            return checkpoint == null ? null : checkpoint.phase();
        }
    }

    /** Convenience for tests and adapters; preserves insertion order for deterministic JSON. */
    public static Map<UsageKey, Usage> usage(Map<UsageKey, Usage> source) {
        return source == null ? Map.of() : new LinkedHashMap<>(source);
    }
}
