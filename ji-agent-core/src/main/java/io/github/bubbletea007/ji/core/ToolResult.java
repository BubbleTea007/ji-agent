package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable result returned by an {@link AgentTool}. */
public record ToolResult(List<Content> content, boolean isError, Effect effect, Usage usage, Object details) {

    public ToolResult {
        content = content == null ? List.of() : List.copyOf(content);
        effect = effect == null ? new Effect.None() : effect;
    }

    /** Strongly typed control-plane effect carried by a tool result. */
    public sealed interface Effect permits Effect.None, Effect.Suspend, Effect.Terminate, Effect.Handoff {
        record None() implements Effect {}

        record Suspend(Map<String, String> metadata) implements Effect {
            public Suspend {
                metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
            }
        }

        record Terminate() implements Effect {}

        record Handoff(io.github.bubbletea007.ji.core.Handoff.Transfer transfer) implements Effect {
            public Handoff {
                Objects.requireNonNull(transfer, "transfer");
            }
        }
    }

    public static ToolResult of(List<Content> content) {
        return new ToolResult(content, false, new Effect.None(), null, null);
    }

    public static ToolResult text(String v) {
        return new ToolResult(List.of(Content.text(v == null ? "" : v)), false, new Effect.None(), null, null);
    }

    public static ToolResult error(String msg) {
        return new ToolResult(
                List.of(Content.text(msg == null ? "Tool failed" : msg)), true, new Effect.None(), null, null);
    }

    public static ToolResult structured(Object v) {
        return new ToolResult(List.of(Content.text(JsonCodec.write(v))), false, new Effect.None(), null, v);
    }

    public static ToolResult terminating(String text, Object details) {
        return new ToolResult(
                List.of(Content.text(text == null ? "" : text)), false, new Effect.Terminate(), null, details);
    }

    public static ToolResult terminating(String text) {
        return terminating(text, null);
    }

    public static ToolResult handoff(String text, Handoff.Transfer transfer) {
        return new ToolResult(
                List.of(Content.text(text == null ? "" : text)), false, new Effect.Handoff(transfer), null, null);
    }

    /**
     * Requests a durable suspension of the current run. The tool call is left unpaired in the
     * session log; the caller resumes it via {@code AgentSession.resume(ResumeInput)}.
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
                new Effect.Suspend(metadata),
                Usage.ZERO,
                null);
    }

    /** True when this result is a suspension request rather than a completed tool execution. */
    public boolean isSuspended() {
        return effect instanceof Effect.Suspend;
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
        return new ToolResult(content, v, effect, usage, details);
    }

    public ToolResult withEffect(Effect v) {
        return new ToolResult(content, isError, v, usage, details);
    }

    public ToolResult withUsage(Usage v) {
        return new ToolResult(content, isError, effect, v, details);
    }

    public ToolResult withDetails(Object v) {
        return new ToolResult(content, isError, effect, usage, v);
    }

    public <T> Optional<T> detailsAs(Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (details == null) return Optional.empty();
        return Optional.ofNullable(type.isInstance(details) ? type.cast(details) : JsonCodec.convert(details, type));
    }
}
