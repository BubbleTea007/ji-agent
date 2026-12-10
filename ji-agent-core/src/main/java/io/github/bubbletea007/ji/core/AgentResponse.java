package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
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
        Metrics metrics) {

    /**
     * Zero-dependency kernel execution telemetry captured across an agent run.
     *
     * @param firstTokenMs time to first streamed assistant event in milliseconds ({@code -1} if none)
     * @param modelDurationMs cumulative wall-clock time spent in model calls
     * @param toolDurationMs cumulative wall-clock time spent executing tools
     * @param toolCalls total tool calls executed (including errors)
     * @param toolErrors total tool calls that returned an error
     * @param eagerToolHits read-only idempotent tool calls overlapped during model streaming
     */
    public record Metrics(
            long firstTokenMs,
            long modelDurationMs,
            long toolDurationMs,
            int toolCalls,
            int toolErrors,
            int eagerToolHits) {
        public static final Metrics EMPTY = new Metrics(-1, 0, 0, 0, 0, 0);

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
    }

    /** Typed structured-output result paired with the full {@link AgentResponse}. */
    public record Structured<T>(T value, AgentResponse response) {
        public Structured {
            Objects.requireNonNull(response, "response");
        }
    }

    public AgentResponse {
        newMessages = newMessages == null ? List.of() : List.copyOf(newMessages);
        allMessages = allMessages == null ? List.of() : List.copyOf(allMessages);
        usage = usage == null ? Usage.ZERO : usage;
        duration = duration == null ? Duration.ZERO : duration;
        metrics = metrics == null ? Metrics.EMPTY : metrics;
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

    public Optional<String> errorMessage() {
        return finalMessage == null ? Optional.empty() : Optional.ofNullable(finalMessage.errorMessage());
    }
}
