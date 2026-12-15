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
public record AgentResponse(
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

    public AgentResponse {
        newMessages = newMessages == null ? List.of() : List.copyOf(newMessages);
        allMessages = allMessages == null ? List.of() : List.copyOf(allMessages);
        usage = usage == null ? Usage.ZERO : usage;
        duration = duration == null ? Duration.ZERO : duration;
        metrics = metrics == null ? Metrics.EMPTY : metrics;
        logicalRunId = logicalRunId == null || logicalRunId.isBlank() ? null : logicalRunId;
        usageBreakdown = usageBreakdown == null ? Map.of() : Map.copyOf(usageBreakdown);
    }

    /**
     * Backward-compatible constructor for the 0.3.x seven-component shape. New fields default to
     * no logical run id, an empty usage breakdown, and {@code suspended=false}.
     */
    public AgentResponse(
            Message.Assistant finalMessage,
            List<Message> newMessages,
            List<Message> allMessages,
            Usage usage,
            int turns,
            Duration duration,
            Metrics metrics) {
        this(finalMessage, newMessages, allMessages, usage, turns, duration, metrics, null, Map.of(), false);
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

    /** Keeps the diagnostic view compact and avoids logging the full conversation history. */
    @Override
    public String toString() {
        return "AgentResponse[turns=" + turns + ", stopReason=" + stopReason() + ", suspended=" + suspended + ", usage="
                + usage + ", duration=" + duration + ", metrics=" + metrics + "]";
    }
}
