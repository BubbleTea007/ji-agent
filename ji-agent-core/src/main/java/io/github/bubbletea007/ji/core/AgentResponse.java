package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable summary of a completed agent run. */
public final class AgentResponse {

    /**
     * Zero-dependency kernel execution telemetry captured across an agent run.
     */
    public static final class Metrics {
        public static final Metrics EMPTY = new Metrics(-1, 0, 0, 0, 0, 0);

        private final long firstTokenMs;
        private final long modelDurationMs;
        private final long toolDurationMs;
        private final int toolCalls;
        private final int toolErrors;
        private final int eagerToolHits;

        Metrics(
                long firstTokenMs,
                long modelDurationMs,
                long toolDurationMs,
                int toolCalls,
                int toolErrors,
                int eagerToolHits) {
            this.firstTokenMs = firstTokenMs;
            this.modelDurationMs = modelDurationMs;
            this.toolDurationMs = toolDurationMs;
            this.toolCalls = toolCalls;
            this.toolErrors = toolErrors;
            this.eagerToolHits = eagerToolHits;
        }

        /** Time to first streamed assistant event in milliseconds ({@code -1} if none). */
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

        /** Read-only idempotent tool calls overlapped during model streaming. */
        public int eagerToolHits() {
            return eagerToolHits;
        }

        public Metrics plus(Metrics other) {
            if (other == null) return this;
            long ttft = firstTokenMs >= 0 ? firstTokenMs : other.firstTokenMs;
            return new Metrics(
                    ttft,
                    modelDurationMs + other.modelDurationMs,
                    toolDurationMs + other.toolDurationMs,
                    toolCalls + other.toolCalls,
                    toolErrors + other.toolErrors,
                    eagerToolHits + other.eagerToolHits);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Metrics other)) return false;
            return firstTokenMs == other.firstTokenMs
                    && modelDurationMs == other.modelDurationMs
                    && toolDurationMs == other.toolDurationMs
                    && toolCalls == other.toolCalls
                    && toolErrors == other.toolErrors
                    && eagerToolHits == other.eagerToolHits;
        }

        @Override
        public int hashCode() {
            return Objects.hash(firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors, eagerToolHits);
        }

        @Override
        public String toString() {
            return "AgentResponse.Metrics[firstTokenMs=" + firstTokenMs + ", modelDurationMs=" + modelDurationMs
                    + ", toolDurationMs=" + toolDurationMs + ", toolCalls=" + toolCalls + ", toolErrors=" + toolErrors
                    + ", eagerToolHits=" + eagerToolHits + "]";
        }
    }

    /** Typed structured-output result paired with the full {@link AgentResponse}. */
    public record Structured<T>(T value, AgentResponse response) {
        public Structured {
            Objects.requireNonNull(response, "response");
        }
    }

    private final Message.Assistant finalMessage;
    private final List<Message> newMessages;
    private final List<Message> allMessages;
    private final Usage usage;
    private final int turns;
    private final Duration duration;
    private final Metrics metrics;

    AgentResponse(
            Message.Assistant finalMessage,
            List<Message> newMessages,
            List<Message> allMessages,
            Usage usage,
            int turns,
            Duration duration,
            Metrics metrics) {
        this.finalMessage = finalMessage;
        this.newMessages = newMessages == null ? List.of() : List.copyOf(newMessages);
        this.allMessages = allMessages == null ? List.of() : List.copyOf(allMessages);
        this.usage = usage == null ? Usage.ZERO : usage;
        this.turns = turns;
        this.duration = duration == null ? Duration.ZERO : duration;
        this.metrics = metrics == null ? Metrics.EMPTY : metrics;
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

    public boolean isRefusal() {
        return finalMessage != null && finalMessage.isRefusal();
    }

    public Optional<String> errorMessage() {
        return finalMessage == null ? Optional.empty() : Optional.ofNullable(finalMessage.errorMessage());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AgentResponse other)) return false;
        return turns == other.turns
                && Objects.equals(finalMessage, other.finalMessage)
                && Objects.equals(newMessages, other.newMessages)
                && Objects.equals(allMessages, other.allMessages)
                && Objects.equals(usage, other.usage)
                && Objects.equals(duration, other.duration)
                && Objects.equals(metrics, other.metrics);
    }

    @Override
    public int hashCode() {
        return Objects.hash(finalMessage, newMessages, allMessages, usage, turns, duration, metrics);
    }

    @Override
    public String toString() {
        return "AgentResponse[turns=" + turns + ", stopReason=" + stopReason() + ", usage=" + usage + ", duration="
                + duration + ", metrics=" + metrics + "]";
    }
}
