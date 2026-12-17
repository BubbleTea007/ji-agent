package io.github.bubbletea007.ji.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Thread-safe, per-run typed attribute bag propagated across all lifecycle stages
 * ({@code Run → Turn → Model → Tool}), parallel virtual-thread tool batches, nested
 * {@code Agent.asTool} / {@code Subagents} runs, and tool dispatch without relying on
 * {@link ThreadLocal}.
 */
public final class RunContext {

    /**
     * Identity-keyed typed attribute key; each instance is unique even if names match.
     *
     * <p>Keys created via {@link #of(String)} are inheritable by nested runs (ideal for caller
     * identity, tenant ID, or trace attributes). Keys created via {@link #local(String)} remain
     * strictly scoped to a single run (ideal for per-run middleware counters and scopes).
     */
    public static final class Key<T> {
        private final String name;
        private final boolean inheritable;

        private Key(String name, boolean inheritable) {
            this.name = Objects.requireNonNull(name, "name");
            this.inheritable = inheritable;
        }

        /** Creates an inheritable attribute key propagated to nested child runs. */
        public static <T> Key<T> of(String name) {
            return new Key<>(name, true);
        }

        /** Creates a run-local attribute key never inherited by nested child runs. */
        public static <T> Key<T> local(String name) {
            return new Key<>(name, false);
        }

        public String name() {
            return name;
        }

        public boolean inheritable() {
            return inheritable;
        }

        @Override
        public String toString() {
            return "RunContext.Key[" + name + (inheritable ? "" : ", local") + "]";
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

    /** Returns an immutable point-in-time snapshot of all {@link Key#inheritable()} entries. */
    public Map<Key<?>, Object> inheritableSnapshot() {
        Map<Key<?>, Object> out = new LinkedHashMap<>();
        attributes.forEach((k, v) -> {
            if (k.inheritable()) out.put(k, v);
        });
        return Map.copyOf(out);
    }

    void putAllUnchecked(Map<Key<?>, Object> entries) {
        if (entries == null || entries.isEmpty()) return;
        entries.forEach((k, v) -> {
            if (k != null && v != null) attributes.put(k, v);
        });
    }
}
