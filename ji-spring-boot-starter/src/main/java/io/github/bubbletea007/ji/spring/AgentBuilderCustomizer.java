package io.github.bubbletea007.ji.spring;

import io.github.bubbletea007.ji.core.Agent;

/**
 * Callback interface implemented by Spring beans to customize the auto-configured
 * {@link Agent.Builder} before the singleton {@link Agent} is built.
 */
@FunctionalInterface
public interface AgentBuilderCustomizer {
    void customize(Agent.Builder builder);
}
