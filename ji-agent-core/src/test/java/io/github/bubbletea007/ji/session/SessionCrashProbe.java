package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Message;

/**
 * Recomputes the control-plane facts that must be derivable from the session tree alone:
 * which tool calls of the last assistant message have no committed result yet.
 *
 * <p>This is the test-side oracle for crash matrix row 1 ("assistant committed, checkpoint not
 * written"); production code must implement the same predicate without reading a checkpoint.
 */
final class SessionCrashProbe {
    private SessionCrashProbe() {}

    static List<String> unpairedToolCallIds(List<SessionEntry> entries) {
        return io.github.bubbletea007.ji.core.SessionCheckpoint.View.unpairedToolCalls(rawMessages(entries)).stream()
                .map(io.github.bubbletea007.ji.ai.Content.ToolCall::id)
                .toList();
    }

    static Optional<String> lastAssistantIdWithUnpaired(List<SessionEntry> entries) {
        List<Message> messages = rawMessages(entries);
        if (io.github.bubbletea007.ji.core.SessionCheckpoint.View.unpairedToolCalls(messages)
                .isEmpty()) {
            return Optional.empty();
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof SessionEntry.Message m && m.message() instanceof Message.Assistant) {
                return Optional.of(entries.get(i).id());
            }
        }
        return Optional.empty();
    }

    private static List<Message> rawMessages(List<SessionEntry> entries) {
        List<Message> messages = new ArrayList<>();
        for (SessionEntry entry : entries) {
            if (entry instanceof SessionEntry.Message m) messages.add(m.message());
        }
        return messages;
    }
}
