package io.github.bubbletea007.ji.ai;

import java.time.Duration;

/**
 * Three-stage HTTP/SSE timeout configuration for {@link Models}: response headers ({@code ttfb}),
 * SSE inter-chunk idle gap ({@code idle}), and optional end-to-end request budget ({@code total}).
 *
 * <p>A {@code null} or non-positive duration disables that stage. Enforced explicitly without
 * relying on {@code HttpRequest.Builder.timeout(Duration)} so timeout behavior stays identical
 * across JDK 21, 25, and 26+.
 */
public record Timeouts(Duration ttfb, Duration idle, Duration total) {
    public static final Duration DEFAULT_TTFB = Duration.ofSeconds(60);
    public static final Duration DEFAULT_IDLE = Duration.ofMinutes(2);

    private static final Timeouts DEFAULTS = new Timeouts(DEFAULT_TTFB, DEFAULT_IDLE, null);
    private static final Timeouts UNLIMITED = new Timeouts(null, null, null);

    public Timeouts {
        ttfb = normalize(ttfb);
        idle = normalize(idle);
        total = normalize(total);
    }

    public static Timeouts defaults() {
        return DEFAULTS;
    }

    public static Timeouts unlimited() {
        return UNLIMITED;
    }

    public static Timeouts of(Duration ttfb, Duration idle, Duration total) {
        return new Timeouts(ttfb, idle, total);
    }

    public Timeouts withTtfb(Duration value) {
        return new Timeouts(value, idle, total);
    }

    public Timeouts withIdle(Duration value) {
        return new Timeouts(ttfb, value, total);
    }

    public Timeouts withTotal(Duration value) {
        return new Timeouts(ttfb, idle, value);
    }

    private static Duration normalize(Duration value) {
        return (value == null || value.isZero() || value.isNegative()) ? null : value;
    }
}
