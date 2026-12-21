package io.github.bubbletea007.ji.core;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Package-private per-run usage accounting, token-budget tripwire, and latency/tool metrics
 * extracted from {@link Run}.
 */
final class RunAccounting {
    private final long maxTotalTokens;
    private final CancellationToken cancel;
    private final AgentSession.History history;
    private final UsageSink upstreamSink;
    private final AtomicReference<Usage> totalUsage = new AtomicReference<>(Usage.ZERO);
    private final Map<UsageKey, AtomicReference<Usage>> breakdown = new ConcurrentHashMap<>();
    private final AtomicReference<JiException> budgetExceeded = new AtomicReference<>();
    private long firstTokenMs = -1;
    private long modelDurationMs;
    private long toolDurationMs;
    private int toolCalls;
    private int toolErrors;

    RunAccounting(
            long maxTotalTokens,
            CancellationToken cancel,
            AgentSession.History history,
            UsageSink upstreamSink,
            SessionCheckpoint resumeFrom) {
        this.maxTotalTokens = maxTotalTokens;
        this.cancel = cancel;
        this.history = history;
        this.upstreamSink = upstreamSink;
        if (resumeFrom != null) {
            totalUsage.set(resumeFrom.totalRunUsage());
            resumeFrom.runUsageByKey().forEach((key, usage) -> breakdown.put(key, new AtomicReference<>(usage)));
        }
    }

    void recordUsage(String source, String provider, String modelId, Usage usage, boolean persist) {
        if (usage == null || usage.totalTokens() <= 0) return;
        totalUsage.accumulateAndGet(usage, Usage::plus);
        breakdown
                .computeIfAbsent(new UsageKey(source, provider, modelId), ignored -> new AtomicReference<>(Usage.ZERO))
                .accumulateAndGet(usage, Usage::plus);
        if (persist) history.appendUsage(source, provider, modelId, usage);
        if (upstreamSink != null) upstreamSink.record(source, provider, modelId, usage);
        checkBudgetTripwire();
    }

    void checkBudgetTripwire() {
        if (maxTotalTokens > 0 && totalUsage.get().totalTokens() >= maxTotalTokens) {
            JiException exceeded = new JiException(
                    JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + maxTotalTokens + ")");
            if (budgetExceeded.compareAndSet(null, exceeded)) cancel.cancel();
        }
    }

    void recordFirstTokenIfUnset(long elapsedMs) {
        if (firstTokenMs < 0) firstTokenMs = elapsedMs;
    }

    void addModelDurationMs(long ms) {
        modelDurationMs += ms;
    }

    void addToolDurationMs(long ms) {
        toolDurationMs += ms;
    }

    void recordToolOutcome(boolean isError) {
        toolCalls++;
        if (isError) toolErrors++;
    }

    Usage totalUsage() {
        return totalUsage.get();
    }

    JiException budgetExceeded() {
        return budgetExceeded.get();
    }

    Map<UsageKey, Usage> snapshotBreakdown() {
        Map<UsageKey, Usage> snapshot = new HashMap<>();
        breakdown.forEach((key, value) -> snapshot.put(key, value.get()));
        return Map.copyOf(snapshot);
    }

    AgentResponse.Metrics metrics() {
        return new AgentResponse.Metrics(firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors);
    }
}
