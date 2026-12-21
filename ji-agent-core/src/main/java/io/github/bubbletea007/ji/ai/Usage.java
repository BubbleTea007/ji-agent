package io.github.bubbletea007.ji.ai;

import java.util.List;

/**
 * Token usage for one or more model turns.
 *
 * <p>Cross-provider invariant: {@code input} counts non-cached prompt tokens (excluding
 * {@code cacheRead} and {@code cacheWrite}), while {@code output} counts total generated output
 * tokens (including {@code reasoning} tokens).
 */
public record Usage(long input, long output, long cacheRead, long cacheWrite, long reasoning, long totalTokens) {

    public static final Usage ZERO = new Usage(0, 0, 0, 0, 0, 0);

    public Usage plus(Usage other) {
        if (other == null) return this;
        return new Usage(
                input + other.input,
                output + other.output,
                cacheRead + other.cacheRead,
                cacheWrite + other.cacheWrite,
                reasoning + other.reasoning,
                totalTokens + other.totalTokens);
    }

    /** Fraction of prompt tokens served from provider KV-cache in {@code [0.0, 1.0]}. */
    public double cacheHitRate() {
        long promptTokens = input + cacheRead + cacheWrite;
        return promptTokens <= 0 ? 0.0 : (double) cacheRead / promptTokens;
    }

    /** Aggregates token usage across all {@link Message.Assistant} turns in {@code messages}. */
    public static Usage sum(List<Message> messages) {
        Usage total = ZERO;
        if (messages != null) {
            for (Message m : messages) {
                if (m instanceof Message.Assistant a) total = total.plus(a.usage());
            }
        }
        return total;
    }
}
