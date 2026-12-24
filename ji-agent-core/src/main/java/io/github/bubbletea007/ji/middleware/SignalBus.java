package io.github.bubbletea007.ji.middleware;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Approval;

/**
 * Standalone, virtual-thread-friendly typed signal bus for in-process human approvals and external
 * async callbacks.
 *
 * <p>Lives in {@code ji.middleware} rather than inside {@code AgentSession} so ephemeral runs pay
 * zero allocation overhead when in-process blocking approvals are not used.
 */
public final class SignalBus implements AutoCloseable {
    public static final Key<Approval.Decision> APPROVAL_SIGNAL = Key.of("ji.tool.approval", Approval.Decision.class);

    public record Key<T>(String name, Class<T> type) {
        public Key {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }

        public static <T> Key<T> of(String name, Class<T> type) {
            return new Key<>(name, type);
        }
    }

    public enum DeliveryStatus {
        DELIVERED,
        DUPLICATE,
        CLOSED
    }

    private record EntryKey(Key<?> signal, String id) {}

    private static final int MAX_BUFFERED_SIGNALS = 1024;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<EntryKey, CompletableFuture<Object>> waiters = new HashMap<>();
    private final Map<EntryKey, Object> buffered = new LinkedHashMap<>(16, 0.75f, false) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<EntryKey, Object> eldest) {
            return size() > MAX_BUFFERED_SIGNALS;
        }
    };
    private boolean closed;

    /** Creates an in-process blocking {@link Approval.Handler} backed by this signal bus. */
    public Approval.Handler approvalHandler(Consumer<Approval.Request> onPending, Duration timeout) {
        Objects.requireNonNull(onPending, "onPending");
        return (req, cancel) -> {
            onPending.accept(req);
            return await(APPROVAL_SIGNAL, req.requestId(), timeout, cancel)
                    .orElseGet(
                            () -> Approval.Decision.denied("Approval timed out for tool \"" + req.toolName() + "\""));
        };
    }

    /** Delivers an approval {@link Approval.Decision} for a pending {@link Approval.Request#requestId()}. */
    public DeliveryStatus decideApproval(String requestId, Approval.Decision decision) {
        return deliver(APPROVAL_SIGNAL, requestId, decision);
    }

    public <T> DeliveryStatus deliver(Key<T> signal, String id, T payload) {
        Objects.requireNonNull(signal, "signal");
        Objects.requireNonNull(id, "id");
        signal.type().cast(Objects.requireNonNull(payload, "payload"));
        EntryKey k = new EntryKey(signal, id);
        lock.lock();
        try {
            if (closed) return DeliveryStatus.CLOSED;
            CompletableFuture<Object> waiter = waiters.remove(k);
            if (waiter != null) {
                return waiter.complete(payload) ? DeliveryStatus.DELIVERED : DeliveryStatus.CLOSED;
            }
            if (buffered.containsKey(k)) return DeliveryStatus.DUPLICATE;
            buffered.put(k, payload);
            return DeliveryStatus.DELIVERED;
        } finally {
            lock.unlock();
        }
    }

    @SuppressWarnings("try")
    public <T> Optional<T> await(Key<T> signal, String id, Duration timeout, CancellationToken cancel) {
        Objects.requireNonNull(signal, "signal");
        Objects.requireNonNull(id, "id");
        if (timeout != null && timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be >= 0");
        }
        CancellationToken tok = cancel == null ? CancellationToken.none() : cancel;
        tok.throwIfCancelled();
        EntryKey k = new EntryKey(signal, id);
        CompletableFuture<Object> future;
        lock.lock();
        try {
            if (closed) throw new JiException(JiException.Code.ABORTED, "SignalBus closed");
            if (buffered.containsKey(k)) return Optional.of(signal.type().cast(buffered.remove(k)));
            future = new CompletableFuture<>();
            if (waiters.putIfAbsent(k, future) != null) throw new IllegalStateException("Duplicate waiter: " + id);
        } finally {
            lock.unlock();
        }
        try (CancellationToken.Subscription ignored = tok.onCancel(() -> future.cancel(false))) {
            Object raw;
            if (timeout == null) {
                raw = future.get();
            } else if (timeout.getSeconds() >= Long.MAX_VALUE / 1_000_000_000L) {
                raw = future.get(timeout.getSeconds(), TimeUnit.SECONDS);
            } else {
                raw = future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            }
            return Optional.of(signal.type().cast(raw));
        } catch (TimeoutException e) {
            lock.lock();
            try {
                waiters.remove(k, future);
                if (future.isDone() && !future.isCancelled() && !future.isCompletedExceptionally()) {
                    return Optional.of(signal.type().cast(future.join()));
                }
                future.cancel(false);
            } finally {
                lock.unlock();
            }
            return Optional.empty();
        } catch (CancellationException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Signal wait aborted", e);
        } catch (ExecutionException e) {
            throw new JiException(JiException.Code.INTERNAL, "Signal wait failed", e.getCause());
        } finally {
            lock.lock();
            try {
                waiters.remove(k, future);
            } finally {
                lock.unlock();
            }
        }
    }

    @Override
    public void close() {
        List<CompletableFuture<Object>> pending;
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            pending = List.copyOf(waiters.values());
            waiters.clear();
            buffered.clear();
        } finally {
            lock.unlock();
        }
        pending.forEach(f -> f.cancel(false));
    }
}
