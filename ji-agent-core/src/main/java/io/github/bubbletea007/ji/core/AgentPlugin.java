package io.github.bubbletea007.ji.core;

/**
 * Modular extension bundle configuring tools, interceptors, or options on {@link Agent.Builder}.
 */
@FunctionalInterface
public interface AgentPlugin {
    void configure(Agent.Builder builder);
}
