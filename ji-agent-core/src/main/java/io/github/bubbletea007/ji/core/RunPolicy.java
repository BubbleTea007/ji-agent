package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable run-level execution limits and scheduling policy, locked at the start of each
 * {@link Agent} / {@link AgentSession} run so peer-to-peer {@link Handoff} transfers switch expert
 * identity without altering caller-enforced budgets or timeouts.
 */
public final class RunPolicy {

    public static final RunPolicy DEFAULT = new RunPolicy(
            Agent.DEFAULT_MAX_TURNS, Handoff.DEFAULT_MAX_HANDOFFS, null, 0L, Agent.ToolExecutionMode.PARALLEL);

    private final int maxTurns;
    private final int maxHandoffs;
    private final Duration runTimeout;
    private final long maxTotalTokens;
    private final Agent.ToolExecutionMode toolExecutionMode;

    private RunPolicy(
            int maxTurns,
            int maxHandoffs,
            Duration runTimeout,
            long maxTotalTokens,
            Agent.ToolExecutionMode toolExecutionMode) {
        if (maxTurns < 0) throw new IllegalArgumentException("maxTurns >= 0");
        if (maxHandoffs < 0) throw new IllegalArgumentException("maxHandoffs >= 0");
        if (maxTotalTokens < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
        this.maxTurns = maxTurns;
        this.maxHandoffs = maxHandoffs;
        this.runTimeout = runTimeout;
        this.maxTotalTokens = maxTotalTokens;
        this.toolExecutionMode = toolExecutionMode == null ? Agent.ToolExecutionMode.PARALLEL : toolExecutionMode;
    }

    public int maxTurns() {
        return maxTurns;
    }

    public int maxHandoffs() {
        return maxHandoffs;
    }

    public Duration runTimeout() {
        return runTimeout;
    }

    public long maxTotalTokens() {
        return maxTotalTokens;
    }

    public Agent.ToolExecutionMode toolExecutionMode() {
        return toolExecutionMode;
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RunPolicy that)) return false;
        return maxTurns == that.maxTurns
                && maxHandoffs == that.maxHandoffs
                && maxTotalTokens == that.maxTotalTokens
                && Objects.equals(runTimeout, that.runTimeout)
                && toolExecutionMode == that.toolExecutionMode;
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxTurns, maxHandoffs, runTimeout, maxTotalTokens, toolExecutionMode);
    }

    @Override
    public String toString() {
        return "RunPolicy[maxTurns=" + maxTurns + ", maxHandoffs=" + maxHandoffs + ", runTimeout=" + runTimeout
                + ", maxTotalTokens=" + maxTotalTokens + ", toolExecutionMode=" + toolExecutionMode + "]";
    }
}
