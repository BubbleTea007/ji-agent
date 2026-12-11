package io.github.bubbletea007.ji.ai;

import java.util.List;

/** Immutable input prompt (system prompt, message history, and tool declarations) for a single {@link ChatModel} call. */
public record Prompt(String systemPrompt, List<Message> messages, List<ToolDefinition> tools) {
    public Prompt {
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public static Prompt of(String userMessage) {
        return new Prompt("", List.of(Message.user(userMessage)), List.of());
    }

    public static Prompt of(String systemPrompt, List<Message> messages) {
        return new Prompt(systemPrompt, messages, List.of());
    }

    public static Prompt of(String systemPrompt, List<Message> messages, List<ToolDefinition> tools) {
        return new Prompt(systemPrompt, messages, tools);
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

    public Prompt withMessages(List<Message> updated) {
        return new Prompt(systemPrompt, updated, tools);
    }

    public Prompt withTools(List<ToolDefinition> updated) {
        return new Prompt(systemPrompt, messages, updated);
    }
}
