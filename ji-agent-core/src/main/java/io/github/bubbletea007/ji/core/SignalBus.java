package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;

/** Virtual-thread-friendly typed signal bus for human approvals and external async callbacks. */
public final class SignalBus implements AutoCloseable {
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

    private final Map<EntryKey, CompletableFuture<Object>> waiters = new HashMap<>();
    private final Map<EntryKey, Object> buffered = new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<EntryKey, Object> eldest) {
            return size() > MAX_BUFFERED_SIGNALS;
        }
    };
    private boolean closed;

    public <T> DeliveryStatus deliver(Key<T> signal, String id, T payload) {
        Objects.requireNonNull(signal, "signal");
        Objects.requireNonNull(id, "id");
        signal.type().cast(Objects.requireNonNull(payload, "payload"));
        EntryKey k = new EntryKey(signal, id);
        synchronized (this) {
            if (closed) return DeliveryStatus.CLOSED;
            CompletableFuture<Object> waiter = waiters.remove(k);
            if (waiter != null && waiter.complete(payload)) {
                return DeliveryStatus.DELIVERED;
            }
            if (buffered.containsKey(k)) return DeliveryStatus.DUPLICATE;
            buffered.put(k, payload);
            return DeliveryStatus.DELIVERED;
        }
    }

    public <T> Optional<T> await(Key<T> signal, String id, Duration timeout, CancellationToken cancel) {
        Objects.requireNonNull(signal, "signal");
        Objects.requireNonNull(id, "id");
        CancellationToken tok = cancel == null ? CancellationToken.none() : cancel;
        tok.throwIfCancelled();
        EntryKey k = new EntryKey(signal, id);
        CompletableFuture<Object> future;
        synchronized (this) {
            if (closed) throw new JiException(JiException.Code.ABORTED, "SignalBus closed");
            if (buffered.containsKey(k)) return Optional.of(signal.type().cast(buffered.remove(k)));
            future = new CompletableFuture<>();
            if (waiters.putIfAbsent(k, future) != null) throw new IllegalStateException("Duplicate waiter: " + id);
        }
        try (CancellationToken.Subscription ignored = tok.onCancel(() -> future.cancel(false))) {
            Object raw =
                    timeout == null ? future.get() : future.get(Math.max(0, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return Optional.of(signal.type().cast(raw));
        } catch (TimeoutException e) {
            synchronized (this) {
                waiters.remove(k, future);
                if (future.isDone() && !future.isCancelled() && !future.isCompletedExceptionally()) {
                    return Optional.of(signal.type().cast(future.join()));
                }
                future.cancel(false);
            }
            return Optional.empty();
        } catch (CancellationException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Signal wait aborted", e);
        } catch (ExecutionException e) {
            throw new JiException(JiException.Code.INTERNAL, "Signal wait failed", e.getCause());
        } finally {
            synchronized (this) {
                waiters.remove(k, future);
            }
        }
    }

    @Override
    public void close() {
        List<CompletableFuture<Object>> pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = List.copyOf(waiters.values());
            waiters.clear();
            buffered.clear();
        }
        pending.forEach(f -> f.cancel(false));
    }
}
