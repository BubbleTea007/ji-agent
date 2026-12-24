package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
    private List<ListenerNode> listeners;
    private List<Runnable> detachActions;

    private static final class ListenerNode {
        final Runnable listener;
        final java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);

        ListenerNode(Runnable listener) {
            this.listener = listener;
        }
    }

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
        Runnable fireCancel = () -> Thread.ofVirtual().name("ji-cancel-timeout").start(child::cancel);
        ScheduledFuture<?> future = timeout.getSeconds() >= MAX_NANOS_SECONDS
                ? schedule(fireCancel, timeout.getSeconds(), TimeUnit.SECONDS)
                : schedule(fireCancel, timeout.toNanos(), TimeUnit.NANOSECONDS);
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
        List<ListenerNode> toRun;
        List<Runnable> toDetach;
        synchronized (lock) {
            if (cancelled) return;
            cancelled = true;
            toRun = listeners;
            listeners = null;
            toDetach = detachActions;
            detachActions = null;
        }
        if (toRun != null) {
            for (ListenerNode node : toRun) {
                if (node.active.compareAndSet(true, false)) runSafe(node.listener);
            }
        }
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
        ListenerNode node = null;
        boolean runNow;
        synchronized (lock) {
            runNow = cancelled;
            if (!runNow) {
                if (listeners == null) listeners = new ArrayList<>(2);
                node = new ListenerNode(listener);
                listeners.add(node);
            }
        }
        if (runNow) {
            runSafe(listener);
            return Subscription.EMPTY;
        }
        ListenerNode registered = node;
        return () -> removeListener(registered);
    }

    private void removeListener(ListenerNode node) {
        if (!cancellable || node == null || !node.active.compareAndSet(true, false)) return;
        synchronized (lock) {
            if (listeners != null) listeners.remove(node);
        }
    }

    public void throwIfCancelled() {
        if (cancelled) throw new JiException(JiException.Code.ABORTED, "Operation aborted");
    }

    /**
     * Waits for {@code future} to complete without cancelling it. Cancellation of this token stops
     * waiting with {@link JiException.Code#ABORTED} while the shared future keeps running.
     */
    public <T> T await(CompletableFuture<T> future) {
        return awaitFuture(future, false);
    }

    /**
     * Waits for {@code future} to complete and cooperatively cancels it ({@code cancel(true)}) when
     * this token is cancelled or the waiting thread is interrupted. The caller must own the future.
     */
    public <T> T awaitAndCancel(CompletableFuture<T> future) {
        return awaitFuture(future, true);
    }

    @SuppressWarnings("try")
    private <T> T awaitFuture(CompletableFuture<T> future, boolean cancelOwned) {
        Objects.requireNonNull(future, "future");
        throwIfCancelled();
        if (future.isDone()) return joinFuture(future);
        CompletableFuture<T> gate = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            if (error == null) gate.complete(value);
            else gate.completeExceptionally(error);
        });
        if (gate.isDone()) return joinFuture(gate);
        try (Subscription ignored = onCancel(() -> {
            if (cancelOwned) future.cancel(true);
            gate.cancel(false);
        })) {
            if (isCancelled()) {
                if (cancelOwned) future.cancel(true);
                throw new JiException(JiException.Code.ABORTED, "Operation aborted");
            }
            try {
                return gate.get();
            } catch (CancellationException e) {
                throw new JiException(JiException.Code.ABORTED, "Operation aborted", e);
            } catch (InterruptedException e) {
                if (cancelOwned) future.cancel(true);
                Thread.currentThread().interrupt();
                throw new JiException(JiException.Code.ABORTED, "Operation interrupted", e);
            } catch (ExecutionException e) {
                throw propagateFutureFailure(e.getCause());
            }
        }
    }

    private static <T> T joinFuture(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CancellationException e) {
            throw new JiException(JiException.Code.ABORTED, "Operation aborted", e);
        } catch (java.util.concurrent.CompletionException e) {
            throw propagateFutureFailure(e.getCause());
        }
    }

    private static RuntimeException propagateFutureFailure(Throwable cause) {
        if (cause instanceof RuntimeException re) return re;
        if (cause instanceof Error error) throw error;
        return new JiException(
                JiException.Code.INTERNAL,
                cause != null && cause.getMessage() != null ? cause.getMessage() : "Future failed",
                cause);
    }

    /**
     * Runs an interruptible action while translating cancellation of this token into an interrupt
     * of the current thread. Self-induced interrupts are cleared and external interrupts preserved;
     * a state lock prevents late cancellation from interrupting a reused thread.
     */
    public <T> T runInterruptibly(Callable<T> action) {
        Objects.requireNonNull(action, "action");
        throwIfCancelled();
        Thread current = Thread.currentThread();
        Object stateLock = new Object();
        int[] state = {0}; // 0=RUNNING, 1=CANCELLED, 2=COMPLETED
        Subscription subscription = onCancel(() -> {
            synchronized (stateLock) {
                if (state[0] == 0) {
                    state[0] = 1;
                    current.interrupt();
                }
            }
        });
        T result = null;
        Throwable failure = null;
        boolean cancelledByToken;
        boolean interruptedExternal = false;
        try {
            synchronized (stateLock) {
                cancelledByToken = state[0] == 1;
            }
            if (cancelledByToken) {
                throw new JiException(JiException.Code.ABORTED, "Operation aborted");
            }
            try {
                result = action.call();
            } catch (InterruptedException e) {
                failure = e;
            } catch (Throwable t) {
                failure = t;
            }
        } finally {
            synchronized (stateLock) {
                cancelledByToken = state[0] == 1;
                state[0] = 2;
            }
            subscription.close();
            if (cancelledByToken) {
                Thread.interrupted();
            } else if (failure instanceof InterruptedException) {
                interruptedExternal = true;
            }
        }
        if (interruptedExternal) Thread.currentThread().interrupt();
        if (failure instanceof Error error) throw error;
        if (cancelledByToken) {
            if (failure instanceof JiException je && je.code() == JiException.Code.ABORTED) throw je;
            throw new JiException(JiException.Code.ABORTED, "Operation aborted", failure);
        }
        if (failure != null) {
            if (failure instanceof InterruptedException e) {
                throw new JiException(JiException.Code.ABORTED, "Operation interrupted", e);
            }
            if (failure instanceof RuntimeException re) throw re;
            throw new JiException(
                    JiException.Code.INTERNAL,
                    failure.getMessage() != null ? failure.getMessage() : "Interruptible action failed",
                    failure);
        }
        return result;
    }

    /** Sleeps for {@code duration}, aborting immediately with {@link JiException.Code#ABORTED} if cancelled. */
    @SuppressWarnings("try")
    public void sleep(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throwIfCancelled();
            return;
        }
        long waitValue;
        TimeUnit waitUnit;
        if (duration.getSeconds() >= MAX_NANOS_SECONDS) {
            waitValue = duration.getSeconds();
            waitUnit = TimeUnit.SECONDS;
        } else {
            waitValue = duration.toNanos();
            waitUnit = TimeUnit.NANOSECONDS;
        }
        CountDownLatch gate = new CountDownLatch(1);
        try (Subscription ignored = onCancel(gate::countDown)) {
            if (gate.await(waitValue, waitUnit)) {
                throw new JiException(JiException.Code.ABORTED, "Operation aborted");
            }
            throwIfCancelled();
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
