package io.github.bubbletea007.ji.ai;

import java.util.List;

/** Immutable input context for a single {@code ChatModel} call. */
public record Context(String systemPrompt, List<Message> messages, List<ToolDefinition> tools) {
    public Context {
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public static Context of(String userMessage) {
        return new Context("", List.of(Message.user(userMessage)), List.of());
    }

    public static Context of(String systemPrompt, List<Message> messages) {
        return new Context(systemPrompt, messages, List.of());
    }

    public static Context of(String systemPrompt, List<Message> messages, List<ToolDefinition> tools) {
        return new Context(systemPrompt, messages, tools);
    }

    /** Combines {@link #systemPrompt()} with any non-blank {@link Message.System} entries in order. */
    public String effectiveSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        if (!systemPrompt.isBlank()) sb.append(systemPrompt);
        for (Message m : messages) {
            if (m instanceof Message.System s && !s.text().isBlank()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(s.text());
            }
        }
        return sb.toString();
    }

    public Context withMessages(List<Message> updated) {
        return new Context(systemPrompt, updated, tools);
    }

    public Context withTools(List<ToolDefinition> updated) {
        return new Context(systemPrompt, messages, updated);
    }
}
