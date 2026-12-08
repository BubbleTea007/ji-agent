package io.github.bubbletea007.ji.ai;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/** Immutable conversation message sealed hierarchy. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "role")
@JsonSubTypes({
    @JsonSubTypes.Type(value = Message.System.class, name = "system"),
    @JsonSubTypes.Type(value = Message.User.class, name = "user"),
    @JsonSubTypes.Type(value = Message.Assistant.class, name = "assistant"),
    @JsonSubTypes.Type(value = Message.ToolResult.class, name = "toolResult")
})
public sealed interface Message permits Message.System, Message.User, Message.Assistant, Message.ToolResult {

    record System(String text) implements Message {
        public System {
            text = text == null ? "" : text;
        }
    }

    record User(List<Content> content) implements Message {
        public User {
            content = content == null ? List.of() : List.copyOf(content);
        }

        public String text() {
            return joinText(content);
        }

        public User withContent(List<Content> updated) {
            return new User(updated);
        }
    }

    record Assistant(
            List<Content> content,
            String provider,
            String model,
            Usage usage,
            StopReason stopReason,
            String errorMessage)
            implements Message {

        public Assistant {
            content = content == null ? List.of() : List.copyOf(content);
            provider = provider == null ? "" : provider;
            model = model == null ? "" : model;
            usage = usage == null ? Usage.ZERO : usage;
            stopReason = stopReason == null ? StopReason.STOP : stopReason;
        }

        public String text() {
            return joinText(content);
        }

        public String thinking() {
            StringBuilder sb = new StringBuilder();
            for (Content b : content) if (b instanceof Content.Thinking t) sb.append(t.thinking());
            return sb.toString();
        }

        public List<Content.ToolCall> toolCalls() {
            return content.stream()
                    .filter(Content.ToolCall.class::isInstance)
                    .map(Content.ToolCall.class::cast)
                    .toList();
        }

        public boolean isError() {
            return stopReason == StopReason.ERROR || stopReason == StopReason.ABORTED;
        }

        public Assistant withContent(List<Content> updated) {
            return new Assistant(updated, provider, model, usage, stopReason, errorMessage);
        }

        public static Assistant of(String text) {
            return new Assistant(
                    text == null || text.isEmpty() ? List.of() : List.of(Content.text(text)),
                    "",
                    "",
                    Usage.ZERO,
                    StopReason.STOP,
                    null);
        }
    }

    record ToolResult(String toolCallId, String toolName, List<Content> content, boolean isError) implements Message {

        public ToolResult {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            content = content == null ? List.of() : List.copyOf(content);
        }

        public String text() {
            return joinText(content);
        }

        public ToolResult withContent(List<Content> updated) {
            return new ToolResult(toolCallId, toolName, updated, isError);
        }
    }

    static System system(String text) {
        return new System(text);
    }

    static User user(String text) {
        return new User(List.of(Content.text(text)));
    }

    static User user(List<Content> content) {
        return new User(content);
    }

    static Assistant assistant(String text) {
        return Assistant.of(text);
    }

    static ToolResult toolResult(String id, String name, List<Content> c, boolean err) {
        return new ToolResult(id, name, c, err);
    }

    static ToolResult toolResult(String id, String name, String text, boolean err) {
        return new ToolResult(id, name, List.of(Content.text(text)), err);
    }

    private static String joinText(List<Content> blocks) {
        StringBuilder sb = new StringBuilder();
        for (Content b : blocks) if (b instanceof Content.Text t) sb.append(t.text());
        return sb.toString();
    }
}
