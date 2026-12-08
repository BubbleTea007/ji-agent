package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Thread-safe cooperative cancellation token with parent-child linking, detach, and abortable sleep. */
public final class CancellationToken implements AutoCloseable {
    private static final CancellationToken NONE = new CancellationToken(false);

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
                Runnable forward = child::cancel;
                p.onCancel(forward);
                if (child.isCancelled()) {
                    p.removeListener(forward);
                    break;
                }
                synchronized (child.lock) {
                    if (child.cancelled) {
                        p.removeListener(forward);
                        break;
                    }
                    if (child.detachActions == null) child.detachActions = new ArrayList<>(2);
                    child.detachActions.add(() -> p.removeListener(forward));
                }
            }
        }
        return child;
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

    /** Detaches this token from any parent tokens to prevent listener leaks on long-lived parents. */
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

    public void onCancel(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        if (!cancellable) return;
        boolean runNow;
        synchronized (lock) {
            runNow = cancelled;
            if (!runNow) {
                if (listeners == null) listeners = new ArrayList<>(2);
                listeners.add(listener);
            }
        }
        if (runNow) runSafe(listener);
    }

    public void removeListener(Runnable listener) {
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
        Runnable onCancel = gate::countDown;
        onCancel(onCancel);
        try {
            if (gate.await(ms, TimeUnit.MILLISECONDS)) {
                throw new JiException(JiException.Code.ABORTED, "Operation aborted");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Operation interrupted", e);
        } finally {
            removeListener(onCancel);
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
