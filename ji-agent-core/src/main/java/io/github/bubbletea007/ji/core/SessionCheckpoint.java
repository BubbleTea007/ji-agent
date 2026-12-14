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
     */
    public record View(
            String leafId,
            SessionCheckpoint checkpoint,
            List<Message> messagesAfterCheckpoint,
            int recoveredHandoffs,
            boolean terminatedAfterAssistant,
            boolean handoffPending,
            String pendingHandoffTarget) {
        public View {
            messagesAfterCheckpoint =
                    messagesAfterCheckpoint == null ? List.of() : List.copyOf(messagesAfterCheckpoint);
            if (recoveredHandoffs < 0) throw new IllegalArgumentException("recoveredHandoffs >= 0");
            pendingHandoffTarget =
                    pendingHandoffTarget == null || pendingHandoffTarget.isBlank() ? null : pendingHandoffTarget;
            if (pendingHandoffTarget != null && !handoffPending) {
                throw new IllegalArgumentException("pendingHandoffTarget requires handoffPending=true");
            }
        }

        /** Backward-compatible view without a resolved pending handoff target. */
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
