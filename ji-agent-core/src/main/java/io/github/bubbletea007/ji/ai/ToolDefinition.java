package io.github.bubbletea007.ji.ai;

import java.util.Objects;

/** Model-facing tool schema declaration sent to a {@code ChatModel}. */
public record ToolDefinition(String name, String description, Schema parameters, boolean strict) {
    public ToolDefinition {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) throw new IllegalArgumentException("Tool name must not be blank");
        description = description == null ? "" : description;
        parameters = parameters == null ? Schema.emptyObject() : parameters;
    }

    public static ToolDefinition of(String name, String description, Schema parameters) {
        return new ToolDefinition(name, description, parameters, true);
    }

    public static ToolDefinition of(String name, String description, Schema parameters, boolean strict) {
        return new ToolDefinition(name, description, parameters, strict);
    }
}
