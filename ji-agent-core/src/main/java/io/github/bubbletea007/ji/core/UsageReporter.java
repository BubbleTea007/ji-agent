package io.github.bubbletea007.ji.core;

import io.github.bubbletea007.ji.ai.Usage;

/**
 * Thread-safe upward usage channel from tools and nested runs into a parent run's accounting.
 *
 * <p>Sources passed to {@link #record(String, String, String, Usage)} are relative to the receiving
 * run's namespace (for example {@code model}, {@code compaction}, or {@code tool:<name>}). Nested
 * prefixes are applied by the core only when usage is forwarded to an outer run. Reports may be
 * issued from any thread; reports arriving after the receiving run has settled are ignored.
 */
@FunctionalInterface
public interface UsageReporter {
    /** Discards all reported usage; useful when no run is active. */
    UsageReporter NOOP = (source, provider, modelId, usage) -> {};

    void record(String source, String provider, String modelId, Usage usage);
}
