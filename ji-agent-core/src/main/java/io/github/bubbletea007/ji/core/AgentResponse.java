package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable summary of a completed agent run. */
public final class AgentResponse {
    private final Message.Assistant finalMessage;
    private final List<Message> newMessages;
    private final List<Message> allMessages;
    private final Usage usage;
    private final int turns;
    private final Duration duration;
    private final Metrics metrics;
    private final String logicalRunId;
    private final Map<UsageKey, Usage> usageBreakdown;
    private final boolean suspended;

    AgentResponse(
            Message.Assistant finalMessage,
            List<Message> newMessages,
            List<Message> allMessages,
            Usage usage,
            int turns,
            Duration duration,
            Metrics metrics,
            String logicalRunId,
            Map<UsageKey, Usage> usageBreakdown,
            boolean suspended) {
        this.finalMessage = finalMessage;
        this.newMessages = newMessages == null ? List.of() : List.copyOf(newMessages);
        this.allMessages = allMessages == null ? List.of() : List.copyOf(allMessages);
        this.usage = usage == null ? Usage.ZERO : usage;
        this.turns = turns;
        this.duration = duration == null ? Duration.ZERO : duration;
        this.metrics = metrics == null ? Metrics.EMPTY : metrics;
        this.logicalRunId = logicalRunId == null || logicalRunId.isBlank() ? null : logicalRunId;
        this.usageBreakdown = usageBreakdown == null ? Map.of() : Map.copyOf(usageBreakdown);
        this.suspended = suspended;
    }

    public Message.Assistant finalMessage() {
        return finalMessage;
    }

    public List<Message> newMessages() {
        return newMessages;
    }

    public List<Message> allMessages() {
        return allMessages;
    }

    public Usage usage() {
        return usage;
    }

    public int turns() {
        return turns;
    }

    public Duration duration() {
        return duration;
    }

    public Metrics metrics() {
        return metrics;
    }

    public String logicalRunId() {
        return logicalRunId;
    }

    public Map<UsageKey, Usage> usageBreakdown() {
        return usageBreakdown;
    }

    public boolean suspended() {
        return suspended;
    }

    /**
     * Zero-dependency kernel execution telemetry captured across an agent run.
     */
    public record Metrics(long firstTokenMs, long modelDurationMs, long toolDurationMs, int toolCalls, int toolErrors) {

        public static final Metrics EMPTY = new Metrics(-1, 0, 0, 0, 0);

        /**
         * Time to first streamed assistant event in milliseconds ({@code -1} if none).
         */
        public long firstTokenMs() {
            return firstTokenMs;
        }

        /** Cumulative wall-clock time spent in model calls in milliseconds. */
        public long modelDurationMs() {
            return modelDurationMs;
        }

        /** Cumulative wall-clock time spent executing tools in milliseconds. */
        public long toolDurationMs() {
            return toolDurationMs;
        }

        /** Total tool calls executed (including errors). */
        public int toolCalls() {
            return toolCalls;
        }

        /** Total tool calls that returned an error. */
        public int toolErrors() {
            return toolErrors;
        }

        public Metrics plus(Metrics other) {
            if (other == null) return this;
            long ttft = firstTokenMs >= 0 ? firstTokenMs : other.firstTokenMs;
            return new Metrics(
                    ttft,
                    modelDurationMs + other.modelDurationMs,
                    toolDurationMs + other.toolDurationMs,
                    toolCalls + other.toolCalls,
                    toolErrors + other.toolErrors);
        }
    }

    /** Typed structured-output result paired with the full {@link AgentResponse}. */
    public record Structured<T>(T value, AgentResponse response) {
        public Structured {
            Objects.requireNonNull(response, "response");
        }
    }

    public double cacheHitRate() {
        return usage.cacheHitRate();
    }

    public String text() {
        return finalMessage == null ? "" : finalMessage.text();
    }

    public String thinking() {
        return finalMessage == null ? "" : finalMessage.thinking();
    }

    public StopReason stopReason() {
        return finalMessage == null ? StopReason.STOP : finalMessage.stopReason();
    }

    public boolean isError() {
        return finalMessage != null && finalMessage.isError();
    }

    /** True when the run stopped at a durable suspension and awaits {@code AgentSession.resume(ResumeInput)}. */
    public boolean isSuspended() {
        return suspended;
    }

    public boolean isRefusal() {
        return finalMessage != null && finalMessage.isRefusal();
    }

    public Optional<String> errorMessage() {
        return finalMessage == null ? Optional.empty() : Optional.ofNullable(finalMessage.errorMessage());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AgentResponse that)) return false;
        return turns == that.turns
                && suspended == that.suspended
                && Objects.equals(finalMessage, that.finalMessage)
                && Objects.equals(newMessages, that.newMessages)
                && Objects.equals(allMessages, that.allMessages)
                && Objects.equals(usage, that.usage)
                && Objects.equals(duration, that.duration)
                && Objects.equals(metrics, that.metrics)
                && Objects.equals(logicalRunId, that.logicalRunId)
                && Objects.equals(usageBreakdown, that.usageBreakdown);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                finalMessage,
                newMessages,
                allMessages,
                usage,
                turns,
                duration,
                metrics,
                logicalRunId,
                usageBreakdown,
                suspended);
    }

    /** Keeps the diagnostic view compact and avoids logging the full conversation history. */
    @Override
    public String toString() {
        return "AgentResponse[turns=" + turns + ", stopReason=" + stopReason() + ", suspended=" + suspended + ", usage="
                + usage + ", duration=" + duration + ", metrics=" + metrics + "]";
    }
}
