package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable result of compacting older conversation history into a summary + retained recent tail. */
public record Compaction(
        String summary, int keepFromIndex, int tokensBefore, Usage usage, Map<String, Object> details) {

    public enum Reason {
        MANUAL,
        THRESHOLD,
        OVERFLOW
    }

    /** Metadata describing why a compaction was triggered. */
    public record Request(Reason reason, boolean willRetry, CancellationToken cancellation) {
        public Request {
            reason = reason == null ? Reason.MANUAL : reason;
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public static Request manual(CancellationToken cancellation) {
            return new Request(Reason.MANUAL, false, cancellation);
        }
    }

    public Compaction {
        summary = summary == null ? "" : summary;
        if (keepFromIndex < 0) throw new IllegalArgumentException("keepFromIndex >= 0");
        if (tokensBefore < 0) throw new IllegalArgumentException("tokensBefore >= 0");
        usage = usage == null ? Usage.ZERO : usage;
        details = JsonCodec.deepCopyMap(details);
    }

    private static final String SUMMARY_PREFIX = "[Conversation summary]\n";

    public static Message summaryMessage(String summary) {
        return Message.user(SUMMARY_PREFIX + summary);
    }

    static boolean isSummaryMessage(Message message) {
        return message instanceof Message.User u && u.text().startsWith(SUMMARY_PREFIX);
    }

    /** Applies this compaction to an in-memory message list, preserving the tail from {@code keepFromIndex}. */
    public List<Message> applyTo(List<Message> messages) {
        Objects.requireNonNull(messages, "messages");
        if (keepFromIndex > messages.size()) {
            throw new IllegalArgumentException(
                    "keepFromIndex (" + keepFromIndex + ") exceeds message count (" + messages.size() + ")");
        }
        List<Message> out = new ArrayList<>(1 + messages.size() - keepFromIndex);
        if (!summary.isBlank()) out.add(summaryMessage(summary));
        out.addAll(messages.subList(keepFromIndex, messages.size()));
        return List.copyOf(out);
    }
}
