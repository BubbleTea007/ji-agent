package io.github.bubbletea007.ji.session;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Append-only persistent storage SPI for {@link SessionHeader}s and {@link SessionEntry} trees. */
public interface SessionStore {
    List<SessionEntry> load(String sessionId);

    void append(String sessionId, SessionEntry entry);

    default void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        for (SessionEntry entry : entries) append(sessionId, entry);
    }

    void delete(String sessionId);

    Set<String> listIds();

    default Optional<SessionHeader> loadHeader(String sessionId) {
        return Optional.empty();
    }

    default void writeHeader(String sessionId, SessionHeader header) {}

    static SessionStore inMemory() {
        return new SessionStore() {
            private final ConcurrentHashMap<String, SessionHeader> headers = new ConcurrentHashMap<>();
            private final ConcurrentHashMap<String, List<SessionEntry>> data = new ConcurrentHashMap<>();

            @Override
            public Optional<SessionHeader> loadHeader(String id) {
                return Optional.ofNullable(headers.get(Objects.requireNonNull(id, "sessionId")));
            }

            @Override
            public void writeHeader(String id, SessionHeader header) {
                headers.putIfAbsent(Objects.requireNonNull(id, "sessionId"), Objects.requireNonNull(header, "header"));
            }

            @Override
            public List<SessionEntry> load(String id) {
                List<SessionEntry> copy = new ArrayList<>();
                data.computeIfPresent(Objects.requireNonNull(id, "sessionId"), (k, list) -> {
                    copy.addAll(list);
                    return list;
                });
                return List.copyOf(copy);
            }

            @Override
            public void append(String id, SessionEntry entry) {
                appendAll(id, List.of(Objects.requireNonNull(entry, "entry")));
            }

            @Override
            public void appendAll(String id, List<? extends SessionEntry> entries) {
                Objects.requireNonNull(id, "sessionId");
                List<SessionEntry> copy = List.copyOf(Objects.requireNonNull(entries, "entries"));
                if (copy.isEmpty()) return;
                data.compute(id, (k, list) -> {
                    List<SessionEntry> target = list != null ? list : new ArrayList<>();
                    target.addAll(copy);
                    return target;
                });
            }

            @Override
            public void delete(String id) {
                Objects.requireNonNull(id, "sessionId");
                data.compute(id, (k, v) -> {
                    headers.remove(id);
                    return null;
                });
            }

            @Override
            public Set<String> listIds() {
                Set<String> ids = new LinkedHashSet<>(headers.keySet());
                ids.addAll(data.keySet());
                return Set.copyOf(ids);
            }
        };
    }
}
