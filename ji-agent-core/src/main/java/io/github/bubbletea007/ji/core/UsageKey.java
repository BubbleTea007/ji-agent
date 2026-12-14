package io.github.bubbletea007.ji.core;

/**
 * Immutable grouping key for lossless usage accounting.
 *
 * <p>{@code source} identifies the producer ({@code model}, {@code compaction},
 * {@code tool:<name>}, or a nested prefix such as {@code tool:outer/tool:inner});
 * {@code provider} and {@code modelId} identify the billed model. Blank values are normalized so
 * the key is always safe for {@code Map.copyOf}.
 */
public record UsageKey(String source, String provider, String modelId) {
    public UsageKey {
        source = source == null || source.isBlank() ? "model" : source;
        provider = provider == null ? "" : provider;
        modelId = modelId == null ? "" : modelId;
    }

    public static UsageKey of(String source, String provider, String modelId) {
        return new UsageKey(source, provider, modelId);
    }
}
