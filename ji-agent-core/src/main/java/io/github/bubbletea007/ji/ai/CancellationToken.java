package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Thread-safe cooperative cancellation token with parent-child linking, timeout, detach, and abortable sleep. */
public final class CancellationToken implements AutoCloseable {
    private static final CancellationToken NONE = new CancellationToken(false);

    /** Idempotent handle for detaching a cancellation listener via try-with-resources. */
    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        Subscription EMPTY = () -> {};

        @Override
        void close();
    }

    private static final class Timer {
        static final ScheduledThreadPoolExecutor EXECUTOR = create();

        private static ScheduledThreadPoolExecutor create() {
            ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "ji-timer");
                t.setDaemon(true);
                return t;
            });
            exec.setRemoveOnCancelPolicy(true);
            return exec;
        }
    }

    private final boolean cancellable;
    private final Object lock = new Object();
    private volatile boolean cancelled;
    private List<Runnable> listeners;
    private List<Runnable> detachActions;

    public CancellationToken() {
        this(true);
    }

    private CancellationToken(boolean cancellable) {
        this.cancellable = cancellable;
    }

    /** Returns a shared, allocation-free, non-cancellable sentinel token. */
    public static CancellationToken none() {
        return NONE;
    }

    public static CancellationToken linked(CancellationToken... parents) {
        CancellationToken child = new CancellationToken();
        if (parents != null) {
            for (CancellationToken p : parents) {
                if (p == null || !p.cancellable) continue;
                Subscription sub = p.onCancel(child::cancel);
                if (child.isCancelled()) {
                    sub.close();
                    break;
                }
                synchronized (child.lock) {
                    if (child.cancelled) {
                        sub.close();
                        break;
                    }
                    if (child.detachActions == null) child.detachActions = new ArrayList<>(2);
                    child.detachActions.add(sub::close);
                }
            }
        }
        return child;
    }

    /**
     * Returns a child token linked to {@code parents} that automatically cancels after
     * {@code timeout} (if positive). Closing or detaching the token cancels the pending timer.
     */
    private static final long MAX_NANOS_SECONDS = Long.MAX_VALUE / 1_000_000_000L;

    public static CancellationToken withTimeout(Duration timeout, CancellationToken... parents) {
        CancellationToken child = linked(parents);
        if (timeout == null || timeout.isZero() || timeout.isNegative() || child.isCancelled()) {
            return child;
        }
        ScheduledFuture<?> future = timeout.getSeconds() >= MAX_NANOS_SECONDS
                ? schedule(child::cancel, timeout.getSeconds(), TimeUnit.SECONDS)
                : schedule(child::cancel, timeout.toNanos(), TimeUnit.NANOSECONDS);
        synchronized (child.lock) {
            if (child.cancelled) {
                future.cancel(false);
            } else {
                if (child.detachActions == null) child.detachActions = new ArrayList<>(2);
                child.detachActions.add(() -> future.cancel(false));
            }
        }
        return child;
    }

    static ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
        return Timer.EXECUTOR.schedule(task, delay, unit);
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public void cancel() {
        if (!cancellable) return;
        List<Runnable> toRun;
        List<Runnable> toDetach;
        synchronized (lock) {
            if (cancelled) return;
            cancelled = true;
            toRun = listeners;
            listeners = null;
            toDetach = detachActions;
            detachActions = null;
        }
        runAllSafe(toRun);
        runAllSafe(toDetach);
    }

    /** Detaches this token from any parent tokens and cancels any pending timeout timer. */
    public void detach() {
        if (!cancellable) return;
        List<Runnable> toDetach;
        synchronized (lock) {
            toDetach = detachActions;
            detachActions = null;
        }
        runAllSafe(toDetach);
    }

    @Override
    public void close() {
        detach();
    }

    /**
     * Registers {@code listener} to run once upon cancellation (or immediately if already cancelled)
     * and returns an idempotent {@link Subscription} that unregisters it when closed.
     */
    public Subscription onCancel(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        if (!cancellable) return Subscription.EMPTY;
        boolean runNow;
        synchronized (lock) {
            runNow = cancelled;
            if (!runNow) {
                if (listeners == null) listeners = new ArrayList<>(2);
                listeners.add(listener);
            }
        }
        if (runNow) {
            runSafe(listener);
            return Subscription.EMPTY;
        }
        return () -> removeListener(listener);
    }

    private void removeListener(Runnable listener) {
        if (!cancellable || listener == null) return;
        synchronized (lock) {
            if (listeners != null) listeners.remove(listener);
        }
    }

    public void throwIfCancelled() {
        if (cancelled) throw new JiException(JiException.Code.ABORTED, "Operation aborted");
    }

    /** Sleeps for {@code duration}, aborting immediately with {@link JiException.Code#ABORTED} if cancelled. */
    public void sleep(Duration duration) {
        long ms = duration == null ? 0 : duration.toMillis();
        if (ms <= 0) {
            throwIfCancelled();
            return;
        }
        CountDownLatch gate = new CountDownLatch(1);
        try (Subscription ignored = onCancel(gate::countDown)) {
            if (gate.await(ms, TimeUnit.MILLISECONDS)) {
                throw new JiException(JiException.Code.ABORTED, "Operation aborted");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Operation interrupted", e);
        }
    }

    private static void runAllSafe(List<Runnable> actions) {
        if (actions != null) actions.forEach(CancellationToken::runSafe);
    }

    private static void runSafe(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
        }
    }
}
