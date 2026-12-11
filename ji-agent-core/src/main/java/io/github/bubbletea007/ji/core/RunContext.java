package io.github.bubbletea007.ji.core;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Thread-safe, per-run typed attribute bag propagated across all lifecycle stages
 * ({@code Run → Turn → Model → Tool}), parallel virtual-thread tool batches, and eager tool
 * dispatch without relying on {@link ThreadLocal}.
 */
public final class RunContext {

    /** Identity-keyed typed attribute key; each instance is unique even if names match. */
    public static final class Key<T> {
        private final String name;

        private Key(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public static <T> Key<T> of(String name) {
            return new Key<>(name);
        }

        public String name() {
            return name;
        }

        @Override
        public String toString() {
            return "RunContext.Key[" + name + "]";
        }
    }

    private final ConcurrentHashMap<Key<?>, Object> attributes = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public <T> T get(Key<T> key) {
        return (T) attributes.get(Objects.requireNonNull(key, "key"));
    }

    public <T> void set(Key<T> key, T value) {
        Objects.requireNonNull(key, "key");
        if (value == null) attributes.remove(key);
        else attributes.put(key, value);
    }

    @SuppressWarnings("unchecked")
    public <T> T computeIfAbsent(Key<T> key, Supplier<T> factory) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(factory, "factory");
        return (T) attributes.computeIfAbsent(key, ignored -> Objects.requireNonNull(factory.get(), "value"));
    }

    @SuppressWarnings("unchecked")
    public <T> T remove(Key<T> key) {
        return (T) attributes.remove(Objects.requireNonNull(key, "key"));
    }
}
