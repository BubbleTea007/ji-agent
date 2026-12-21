package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable run-level execution limits and scheduling policy, locked at the start of each
 * {@link Agent} / {@link AgentSession} run so peer-to-peer {@link Handoff} transfers switch expert
 * identity without altering caller-enforced budgets or timeouts.
 */
public record RunPolicy(
        int maxTurns,
        int maxHandoffs,
        Duration runTimeout,
        long maxTotalTokens,
        Agent.ToolExecutionMode toolExecutionMode) {

    public static final RunPolicy DEFAULT = new RunPolicy(
            Agent.DEFAULT_MAX_TURNS, Handoff.DEFAULT_MAX_HANDOFFS, null, 0L, Agent.ToolExecutionMode.PARALLEL);

    public RunPolicy {
        if (maxTurns < 0) throw new IllegalArgumentException("maxTurns >= 0");
        if (maxHandoffs < 0) throw new IllegalArgumentException("maxHandoffs >= 0");
        if (maxTotalTokens < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
        toolExecutionMode = toolExecutionMode == null ? Agent.ToolExecutionMode.PARALLEL : toolExecutionMode;
    }

    public RunPolicy withMaxTurns(int value) {
        return new RunPolicy(value, maxHandoffs, runTimeout, maxTotalTokens, toolExecutionMode);
    }

    public RunPolicy withMaxHandoffs(int value) {
        return new RunPolicy(maxTurns, value, runTimeout, maxTotalTokens, toolExecutionMode);
    }

    public RunPolicy withRunTimeout(Duration value) {
        return new RunPolicy(maxTurns, maxHandoffs, value, maxTotalTokens, toolExecutionMode);
    }

    public RunPolicy withMaxTotalTokens(long value) {
        return new RunPolicy(maxTurns, maxHandoffs, runTimeout, value, toolExecutionMode);
    }

    public RunPolicy withToolExecutionMode(Agent.ToolExecutionMode value) {
        return new RunPolicy(maxTurns, maxHandoffs, runTimeout, maxTotalTokens, Objects.requireNonNull(value, "mode"));
    }
}
