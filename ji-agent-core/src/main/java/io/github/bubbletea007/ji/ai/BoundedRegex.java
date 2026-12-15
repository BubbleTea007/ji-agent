package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ReDoS-resilient regular-expression helpers using bounded pattern length and a deadline-checked
 * {@link CharSequence} wrapper so catastrophic backtracking fails fast instead of pinning a thread.
 */
public final class BoundedRegex {
    public static final int DEFAULT_MAX_PATTERN_LENGTH = 2_048;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMillis(250);
    private static final int CHECK_MASK = 0xFF;
    private static final int MAX_CACHED_PATTERNS = 128;
    private static final Map<String, Pattern> PATTERN_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Pattern> eldest) {
            return size() > MAX_CACHED_PATTERNS;
        }
    };

    private BoundedRegex() {}

    /** Raised when regex evaluation exceeds its configured wall-clock deadline. */
    public static final class RegexTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RegexTimeoutException(String message) {
            super(message);
        }
    }

    public static Pattern compile(String regex) {
        return compile(regex, 0, DEFAULT_MAX_PATTERN_LENGTH);
    }

    public static Pattern compile(String regex, int flags) {
        return compile(regex, flags, DEFAULT_MAX_PATTERN_LENGTH);
    }

    public static Pattern compile(String regex, int flags, int maxPatternLength) {
        Objects.requireNonNull(regex, "regex");
        if (maxPatternLength > 0 && regex.length() > maxPatternLength) {
            throw new IllegalArgumentException("Regex pattern exceeds maximum length (" + maxPatternLength + " chars)");
        }
        return Pattern.compile(regex, flags);
    }

    /** Creates a {@link Matcher} whose character reads abort after {@code timeout} or cancellation. */
    public static Matcher matcher(Pattern pattern, CharSequence input, Duration timeout, CancellationToken cancel) {
        Objects.requireNonNull(pattern, "pattern");
        Objects.requireNonNull(input, "input");
        if (cancel != null) cancel.throwIfCancelled();
        Duration effective = (timeout == null || timeout.isZero() || timeout.isNegative()) ? DEFAULT_TIMEOUT : timeout;
        long deadlineNanos = System.nanoTime() + effective.toNanos();
        return pattern.matcher(new TimedCharSequence(input, 0, input.length(), deadlineNanos, cancel, new int[1]));
    }

    public static boolean find(Pattern pattern, CharSequence input, Duration timeout, CancellationToken cancel) {
        return matcher(pattern, input, timeout, cancel).find();
    }

    public static boolean find(String regex, CharSequence input) {
        Pattern compiled;
        synchronized (PATTERN_CACHE) {
            compiled = PATTERN_CACHE.get(regex);
        }
        if (compiled == null) {
            compiled = compile(regex);
            synchronized (PATTERN_CACHE) {
                PATTERN_CACHE.put(regex, compiled);
            }
        }
        return find(compiled, input, DEFAULT_TIMEOUT, null);
    }

    private static final class TimedCharSequence implements CharSequence {
        private final CharSequence delegate;
        private final int start;
        private final int end;
        private final long deadlineNanos;
        private final CancellationToken cancel;
        private final int[] ops;

        TimedCharSequence(
                CharSequence delegate, int start, int end, long deadlineNanos, CancellationToken cancel, int[] ops) {
            this.delegate = delegate;
            this.start = start;
            this.end = end;
            this.deadlineNanos = deadlineNanos;
            this.cancel = cancel;
            this.ops = ops;
        }

        private void checkBudget() {
            if ((++ops[0] & CHECK_MASK) == 0) {
                if (cancel != null) cancel.throwIfCancelled();
                if (System.nanoTime() - deadlineNanos > 0) {
                    throw new RegexTimeoutException("Regular expression evaluation timed out");
                }
            }
        }

        @Override
        public int length() {
            return end - start;
        }

        @Override
        public char charAt(int index) {
            checkBudget();
            int pos = start + index;
            if (index < 0 || pos >= end) throw new IndexOutOfBoundsException(index);
            return delegate.charAt(pos);
        }

        @Override
        public CharSequence subSequence(int s, int e) {
            checkBudget();
            if (s < 0 || e < s || start + e > end) {
                throw new IndexOutOfBoundsException("subSequence(" + s + ", " + e + ")");
            }
            return new TimedCharSequence(delegate, start + s, start + e, deadlineNanos, cancel, ops);
        }

        @Override
        public String toString() {
            return delegate.subSequence(start, end).toString();
        }
    }
}
