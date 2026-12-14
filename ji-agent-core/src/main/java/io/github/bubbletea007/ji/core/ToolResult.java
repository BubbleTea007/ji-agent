package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable result returned by an {@link AgentTool}. */
public record ToolResult(List<Content> content, boolean isError, boolean terminating, Usage usage, Object details) {

    public ToolResult {
        content = content == null ? List.of() : List.copyOf(content);
    }

    public static ToolResult text(String v) {
        return new ToolResult(List.of(Content.text(v == null ? "" : v)), false, false, null, null);
    }

    public static ToolResult error(String msg) {
        return new ToolResult(List.of(Content.text(msg == null ? "Tool failed" : msg)), true, false, null, null);
    }

    public static ToolResult structured(Object v) {
        return new ToolResult(List.of(Content.text(JsonCodec.write(v))), false, false, null, v);
    }

    public static ToolResult terminating(String text, Object details) {
        return new ToolResult(List.of(Content.text(text == null ? "" : text)), false, true, null, details);
    }

    /**
     * Requests a durable suspension of the current run. The tool call is left unpaired in the
     * session tree; the caller resumes it via {@code AgentSession.submitActions(...)}.
     */
    public static ToolResult suspended(String reason) {
        return suspended(reason, Map.of());
    }

    /** Suspension with caller-defined metadata copied into the checkpoint. */
    public static ToolResult suspended(String reason, Map<String, String> metadata) {
        String text = reason == null ? "" : reason;
        return new ToolResult(
                text.isEmpty() ? List.of() : List.of(Content.text(text)),
                false,
                false,
                Usage.ZERO,
                new SuspendSignal(text, metadata));
    }

    /** True when this result is a suspension request rather than a completed tool execution. */
    public boolean isSuspended() {
        return details instanceof SuspendSignal;
    }

    Map<String, String> suspendMetadata() {
        return details instanceof SuspendSignal signal ? signal.metadata() : Map.of();
    }

    record SuspendSignal(String reason, Map<String, String> metadata) {
        SuspendSignal {
            reason = reason == null ? "" : reason;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    public String text() {
        StringBuilder sb = new StringBuilder();
        for (Content b : content) {
            if (b instanceof Content.Text t) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t.text());
            }
        }
        return sb.toString();
    }

    public ToolResult withError(boolean v) {
        return new ToolResult(content, v, terminating, usage, details);
    }

    public ToolResult withTerminating(boolean v) {
        return new ToolResult(content, isError, v, usage, details);
    }

    public ToolResult withUsage(Usage v) {
        return new ToolResult(content, isError, terminating, v, details);
    }

    public ToolResult withDetails(Object v) {
        return new ToolResult(content, isError, terminating, usage, v);
    }

    public <T> Optional<T> detailsAs(Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (details == null) return Optional.empty();
        return Optional.ofNullable(type.isInstance(details) ? type.cast(details) : JsonCodec.convert(details, type));
    }
}
