package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Content;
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
        List<SessionTree.Projected> projected = new SessionTree(entries).projectWithIds();
        Set<String> committedResults = new HashSet<>();
        for (SessionTree.Projected p : projected) {
            if (p.message() instanceof Message.ToolResult result) committedResults.add(result.toolCallId());
        }
        for (int i = projected.size() - 1; i >= 0; i--) {
            if (projected.get(i).message() instanceof Message.Assistant assistant) {
                List<String> pending = new ArrayList<>();
                for (Content.ToolCall call : assistant.toolCalls()) {
                    if (!committedResults.contains(call.id())) pending.add(call.id());
                }
                return List.copyOf(pending);
            }
        }
        return List.of();
    }

    static Optional<String> lastAssistantIdWithUnpaired(List<SessionEntry> entries) {
        List<SessionTree.Projected> projected = new SessionTree(entries).projectWithIds();
        Set<String> committedResults = new HashSet<>();
        for (SessionTree.Projected p : projected) {
            if (p.message() instanceof Message.ToolResult result) committedResults.add(result.toolCallId());
        }
        for (int i = projected.size() - 1; i >= 0; i--) {
            if (projected.get(i).message() instanceof Message.Assistant assistant) {
                boolean unpaired =
                        assistant.toolCalls().stream().anyMatch(call -> !committedResults.contains(call.id()));
                return unpaired ? Optional.of(projected.get(i).entryId()) : Optional.empty();
            }
        }
        return Optional.empty();
    }
}
