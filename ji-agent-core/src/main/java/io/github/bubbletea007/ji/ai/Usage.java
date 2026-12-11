package io.github.bubbletea007.ji.ai;

import java.util.List;
import java.util.Objects;

/** Token usage for one or more model turns. */
public final class Usage {

    public static final Usage ZERO = new Usage(0, 0, 0, 0, 0, 0);

    private final long input;
    private final long output;
    private final long cacheRead;
    private final long cacheWrite;
    private final long reasoning;
    private final long totalTokens;

    public Usage(long input, long output, long cacheRead, long cacheWrite, long reasoning, long totalTokens) {
        this.input = input;
        this.output = output;
        this.cacheRead = cacheRead;
        this.cacheWrite = cacheWrite;
        this.reasoning = reasoning;
        this.totalTokens = totalTokens;
    }

    public long input() {
        return input;
    }

    public long output() {
        return output;
    }

    public long cacheRead() {
        return cacheRead;
    }

    public long cacheWrite() {
        return cacheWrite;
    }

    public long reasoning() {
        return reasoning;
    }

    public long totalTokens() {
        return totalTokens;
    }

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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Usage other)) return false;
        return input == other.input
                && output == other.output
                && cacheRead == other.cacheRead
                && cacheWrite == other.cacheWrite
                && reasoning == other.reasoning
                && totalTokens == other.totalTokens;
    }

    @Override
    public int hashCode() {
        return Objects.hash(input, output, cacheRead, cacheWrite, reasoning, totalTokens);
    }

    @Override
    public String toString() {
        return "Usage[input=" + input
                + ", output=" + output
                + ", cacheRead=" + cacheRead
                + ", cacheWrite=" + cacheWrite
                + ", reasoning=" + reasoning
                + ", totalTokens=" + totalTokens
                + "]";
    }
}
