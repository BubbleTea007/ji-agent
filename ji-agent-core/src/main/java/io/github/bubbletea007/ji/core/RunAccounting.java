package io.github.bubbletea007.ji.core;

import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Package-private per-run usage accounting, token-budget tripwire, and latency/tool metrics
 * extracted from {@link Run}.
 *
 * <p>Sources stored locally are always relative to this run. When usage is forwarded to an outer
 * run, this accounting layer qualifies it once with {@code sourcePrefix}: {@code model} maps to the
 * prefix itself, any other source maps to {@code prefix + "/" + source}. Externally reported usage
 * (background tools/subagents) updates counters and budget immediately but queues history
 * persistence for the owning run thread.
 */
final class RunAccounting {
    private record PendingUsage(String source, String provider, String modelId, Usage usage) {}

    private final long maxTotalTokens;
    private final CancellationToken cancel;
    private final AgentSession.History history;
    private final UsageReporter upstreamReporter;
    private final String sourcePrefix;
    private final AtomicReference<Usage> totalUsage = new AtomicReference<>(Usage.ZERO);
    private final Map<UsageKey, AtomicReference<Usage>> breakdown = new ConcurrentHashMap<>();
    private final AtomicReference<JiException> budgetExceeded = new AtomicReference<>();
    private final Object gateLock = new Object();
    private final Queue<PendingUsage> pendingPersist = new ConcurrentLinkedQueue<>();
    private final UsageReporter reporter = this::recordReportedUsage;
    private boolean sealed;
    private boolean drainFailed;
    private long firstTokenMs = -1;
    private long modelDurationMs;
    private long toolDurationMs;
    private int toolCalls;
    private int toolErrors;

    RunAccounting(
            long maxTotalTokens,
            CancellationToken cancel,
            AgentSession.History history,
            UsageReporter upstreamReporter,
            String sourcePrefix,
            SessionCheckpoint resumeFrom) {
        this.maxTotalTokens = maxTotalTokens;
        this.cancel = cancel;
        this.history = history;
        this.upstreamReporter = upstreamReporter;
        this.sourcePrefix = sourcePrefix == null ? "" : sourcePrefix;
        if (resumeFrom != null) {
            totalUsage.set(resumeFrom.totalRunUsage());
            resumeFrom.runUsageByKey().forEach((key, usage) -> breakdown.put(key, new AtomicReference<>(usage)));
        }
    }

    /** Reporter accepting usage relative to this run; safe for background threads. */
    UsageReporter reporter() {
        return reporter;
    }

    /** Records run-thread usage (model replies, compaction, tool results). */
    void recordUsage(String source, String provider, String modelId, Usage usage, boolean persist) {
        if (usage == null || usage.totalTokens() <= 0) return;
        String relative = normalizeSource(source);
        apply(relative, provider, modelId, usage);
        if (persist) history.appendUsage(relative, provider, modelId, usage);
        forward(relative, provider, modelId, usage);
        if (markBudgetExceeded()) cancel.cancel();
    }

    private void recordReportedUsage(String source, String provider, String modelId, Usage usage) {
        if (usage == null || usage.totalTokens() <= 0) return;
        String relative = normalizeSource(source);
        boolean exceeded;
        synchronized (gateLock) {
            if (sealed) return;
            apply(relative, provider, modelId, usage);
            pendingPersist.add(new PendingUsage(relative, provider, modelId, usage));
            exceeded = markBudgetExceeded();
        }
        forward(relative, provider, modelId, usage);
        if (exceeded) cancel.cancel();
    }

    private void apply(String source, String provider, String modelId, Usage usage) {
        totalUsage.accumulateAndGet(usage, Usage::plus);
        breakdown
                .computeIfAbsent(new UsageKey(source, provider, modelId), ignored -> new AtomicReference<>(Usage.ZERO))
                .accumulateAndGet(usage, Usage::plus);
    }

    private void forward(String relativeSource, String provider, String modelId, Usage usage) {
        if (upstreamReporter != null) {
            upstreamReporter.record(qualify(sourcePrefix, relativeSource), provider, modelId, usage);
        }
    }

    static String normalizeSource(String source) {
        return source == null || source.isBlank() ? "model" : source;
    }

    static String qualify(String prefix, String relativeSource) {
        String source = normalizeSource(relativeSource);
        if (prefix == null || prefix.isBlank()) return source;
        return "model".equals(source) ? prefix : prefix + "/" + source;
    }

    /** Closes the external reporting gate once, then persists accepted records on the run thread. */
    void seal() {
        synchronized (gateLock) {
            if (sealed) return;
            sealed = true;
        }
        drain();
    }

    /** Persists externally reported usage records; must be called on the owning run thread. */
    void drain() {
        if (drainFailed) return;
        PendingUsage pending;
        while ((pending = pendingPersist.peek()) != null) {
            try {
                history.appendUsage(pending.source(), pending.provider(), pending.modelId(), pending.usage());
            } catch (RuntimeException | Error e) {
                drainFailed = true;
                throw e;
            }
            pendingPersist.poll();
        }
    }

    private boolean markBudgetExceeded() {
        if (maxTotalTokens > 0 && totalUsage.get().totalTokens() >= maxTotalTokens) {
            JiException exceeded = new JiException(
                    JiException.Code.BUDGET_EXCEEDED, "Exceeded maxTotalTokens (" + maxTotalTokens + ")");
            return budgetExceeded.compareAndSet(null, exceeded);
        }
        return false;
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
