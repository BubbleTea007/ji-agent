package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Content;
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

    /** Raw-branch recovery facts produced by {@code SessionLog} or the in-memory fallback. */
    public record View(
            String leafId,
            SessionCheckpoint checkpoint,
            TailKind tailKind,
            boolean sealedByCompletedCheckpoint,
            List<Content.ToolCall> unpairedToolCalls,
            int recoveredTurn,
            int recoveredHandoffs,
            Map<UsageKey, Usage> recoveredUsage) {

        public enum TailKind {
            EMPTY,
            USER,
            TOOL_RESULT,
            ASSISTANT
        }

        public View {
            tailKind = tailKind == null ? TailKind.EMPTY : tailKind;
            unpairedToolCalls = unpairedToolCalls == null ? List.of() : List.copyOf(unpairedToolCalls);
            if (recoveredTurn < 0) throw new IllegalArgumentException("recoveredTurn >= 0");
            if (recoveredHandoffs < 0) throw new IllegalArgumentException("recoveredHandoffs >= 0");
            recoveredUsage = recoveredUsage == null ? Map.of() : Map.copyOf(recoveredUsage);
        }

        /**
         * Builds a checkpoint-less raw view from a message snapshot for in-memory and custom
         * histories. Tail classification and unpaired-call detection use the same rules as the raw
         * branch scanner.
         */
        public static View fromMessages(List<Message> messages) {
            List<Message> snapshot = messages == null ? List.of() : messages;
            TailKind tail = tailKind(snapshot);
            List<Content.ToolCall> unpaired = unpairedToolCalls(snapshot);
            int turn = 0;
            Map<UsageKey, Usage> usage = new LinkedHashMap<>();
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                Message message = snapshot.get(i);
                if (message instanceof Message.User) break;
                if (message instanceof Message.Assistant assistant) {
                    turn++;
                    addUsage(usage, "model", assistant.provider(), assistant.model(), assistant.usage());
                }
            }
            return new View(null, null, tail, false, unpaired, turn, 0, usage);
        }

        public static TailKind tailKind(List<Message> messages) {
            if (messages == null) return TailKind.EMPTY;
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message message = messages.get(i);
                if (Compaction.isSummaryMessage(message)) continue;
                if (message instanceof Message.User) return TailKind.USER;
                if (message instanceof Message.ToolResult) return TailKind.TOOL_RESULT;
                if (message instanceof Message.Assistant) return TailKind.ASSISTANT;
            }
            return TailKind.EMPTY;
        }

        public static List<Content.ToolCall> unpairedToolCalls(List<Message> messages) {
            if (messages == null) return List.of();
            int lastAssistant = -1;
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i) instanceof Message.Assistant) {
                    lastAssistant = i;
                    break;
                }
            }
            if (lastAssistant < 0) return List.of();
            Message.Assistant assistant = (Message.Assistant) messages.get(lastAssistant);
            Set<String> results = new HashSet<>();
            for (int i = lastAssistant + 1; i < messages.size(); i++) {
                if (messages.get(i) instanceof Message.ToolResult result) results.add(result.toolCallId());
            }
            List<Content.ToolCall> pending = new ArrayList<>();
            for (Content.ToolCall call : assistant.toolCalls()) {
                if (!results.contains(call.id())) pending.add(call);
            }
            return List.copyOf(pending);
        }

        public boolean hasConversation() {
            return tailKind != TailKind.EMPTY;
        }

        public boolean hasCheckpoint() {
            return checkpoint != null;
        }

        public Phase phase() {
            return checkpoint == null ? null : checkpoint.phase();
        }
    }

    private static void addUsage(
            Map<UsageKey, Usage> usage, String source, String provider, String modelId, Usage value) {
        if (value == null || value.totalTokens() <= 0) return;
        usage.merge(new UsageKey(source, provider, modelId), value, Usage::plus);
    }

    /** Convenience for tests and adapters; preserves insertion order for deterministic JSON. */
    public static Map<UsageKey, Usage> usage(Map<UsageKey, Usage> source) {
        return source == null ? Map.of() : new LinkedHashMap<>(source);
    }
}
