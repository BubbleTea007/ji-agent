package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.Objects;

/** Unchecked exception for {@code ji-agent} runtime failures with optional structured retry hints. */
public final class JiException extends RuntimeException {
    public enum Code {
        INVALID_JSON,
        INVALID_CONFIG,
        AUTH,
        PROVIDER,
        ABORTED,
        TIMEOUT,
        BUDGET_EXCEEDED,
        GUARDRAIL,
        SESSION,
        TOOL,
        INTERNAL
    }

    private static final long serialVersionUID = 1L;
    private final Code code;
    private final boolean retryable;
    private final Duration retryAfter;

    public JiException(Code code, String message) {
        this(code, message, null, false, null);
    }

    public JiException(Code code, String message, Throwable cause) {
        this(code, message, cause, false, null);
    }

    public JiException(Code code, String message, Throwable cause, boolean retryable, Duration retryAfter) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.retryable = retryable;
        this.retryAfter = retryAfter;
    }

    public static JiException retryable(Code code, String message, Throwable cause, Duration retryAfter) {
        return new JiException(code, message, cause, true, retryAfter);
    }

    public Code code() {
        return code;
    }

    public boolean is(Code expected) {
        return code == expected;
    }

    public boolean retryable() {
        return retryable;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
