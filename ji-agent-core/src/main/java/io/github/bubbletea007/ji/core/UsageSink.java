package io.github.bubbletea007.ji.core;

import io.github.bubbletea007.ji.ai.Usage;

/**
 * Package-private upward usage channel: a parent {@link Run} installs one in its
 * {@link RunContext} so nested runs ({@code Agent.asTool}, handoffs inside subagents) can report
 * each completed turn immediately instead of waiting for {@code AgentResponse}.
 */
@FunctionalInterface
interface UsageSink {
    void record(String source, String provider, String modelId, Usage usage);
}
