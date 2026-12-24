package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Immutable stream-safe exponential backoff retry policy for {@link ChatModel#withRetry(RetryPolicy)}.
 *
 * <p>Retries only occur on retryable {@link JiException} failures raised before the first
 * {@link AssistantEvent} is emitted.
 */
public record RetryPolicy(
        int maxRetries, Duration initialDelay, Duration maxDelay, double jitter, Duration maxRetryAfter) {
    public static final Duration DEFAULT_INITIAL_DELAY = Duration.ofMillis(500);
    public static final Duration DEFAULT_MAX_DELAY = Duration.ofSeconds(8);
    public static final double DEFAULT_JITTER = 0.25;
    public static final Duration DEFAULT_MAX_RETRY_AFTER = Duration.ofSeconds(30);

    public RetryPolicy {
        if (maxRetries < 0) throw new IllegalArgumentException("maxRetries must be >= 0");
        initialDelay = initialDelay == null ? DEFAULT_INITIAL_DELAY : initialDelay;
        maxDelay = maxDelay == null ? DEFAULT_MAX_DELAY : maxDelay;
        maxRetryAfter = maxRetryAfter == null ? DEFAULT_MAX_RETRY_AFTER : maxRetryAfter;
        if (initialDelay.isNegative()) throw new IllegalArgumentException("initialDelay must be >= 0");
        if (maxDelay.isNegative()) throw new IllegalArgumentException("maxDelay must be >= 0");
        if (maxDelay.compareTo(initialDelay) < 0) {
            throw new IllegalArgumentException("maxDelay must be >= initialDelay");
        }
        if (maxRetryAfter.isNegative()) throw new IllegalArgumentException("maxRetryAfter must be >= 0");
        if (!Double.isFinite(jitter) || jitter < 0.0 || jitter > 1.0) {
            throw new IllegalArgumentException("jitter must be in [0.0, 1.0]");
        }
    }

    public static RetryPolicy of(int maxRetries) {
        return new RetryPolicy(
                maxRetries, DEFAULT_INITIAL_DELAY, DEFAULT_MAX_DELAY, DEFAULT_JITTER, DEFAULT_MAX_RETRY_AFTER);
    }

    public static RetryPolicy none() {
        return of(0);
    }

    public RetryPolicy withInitialDelay(Duration value) {
        return new RetryPolicy(maxRetries, value, maxDelay, jitter, maxRetryAfter);
    }

    public RetryPolicy withMaxDelay(Duration value) {
        return new RetryPolicy(maxRetries, initialDelay, value, jitter, maxRetryAfter);
    }

    public RetryPolicy withJitter(double value) {
        return new RetryPolicy(maxRetries, initialDelay, maxDelay, value, maxRetryAfter);
    }

    public RetryPolicy withMaxRetryAfter(Duration value) {
        return new RetryPolicy(maxRetries, initialDelay, maxDelay, jitter, value);
    }

    /**
     * Computes the sleep duration before retry attempt {@code attempt} (1-based), honoring and
     * capping any provider {@code Retry-After} hint via {@link #maxRetryAfter()}.
     */
    public Duration computeDelay(int attempt, Duration serverRetryAfter) {
        if (serverRetryAfter != null && !serverRetryAfter.isNegative()) {
            return serverRetryAfter.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : serverRetryAfter;
        }
        long initMs = initialDelay.toMillis();
        long capMs = Math.max(initMs, maxDelay.toMillis());
        long shift = Math.min(Math.max(0, attempt - 1), 20);
        long baseMs;
        if (initMs == 0) {
            baseMs = 0;
        } else if (initMs > (capMs >> shift)) {
            baseMs = capMs;
        } else {
            baseMs = initMs << shift;
        }
        if (baseMs <= 0 || jitter <= 0.0) return Duration.ofMillis(Math.max(0, baseMs));
        long span = Math.max(1L, Math.round(baseMs * jitter));
        long delta = ThreadLocalRandom.current().nextLong(span);
        return Duration.ofMillis(Math.min(capMs, baseMs + delta));
    }
}
