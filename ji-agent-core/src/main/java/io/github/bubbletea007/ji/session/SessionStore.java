package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Append-only linear persistence SPI for {@link SessionHeader}s and {@link SessionEntry} journals. */
public interface SessionStore {
    /** Header and entries loaded together so callers avoid duplicate scans. */
    record SessionData(Optional<SessionHeader> header, List<SessionEntry> entries) {
        public SessionData {
            header = header == null ? Optional.empty() : header;
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        public boolean exists() {
            return header.isPresent() || !entries.isEmpty();
        }
    }

    List<SessionEntry> load(String sessionId);

    default SessionData loadSession(String sessionId) {
        return new SessionData(loadHeader(sessionId), load(sessionId));
    }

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

    /** Writes an initial header if absent. */
    default void writeHeader(String sessionId, SessionHeader header) {}

    /** Updates an existing header's metadata (e.g., title); defaults to {@link #writeHeader}. */
    default void updateHeader(String sessionId, SessionHeader header) {
        writeHeader(sessionId, header);
    }

    default Optional<Instant> lastUpdatedAt(String sessionId) {
        List<SessionEntry> entries = load(sessionId);
        if (!entries.isEmpty()) return Optional.ofNullable(entries.getLast().timestamp());
        return loadHeader(sessionId).map(SessionHeader::timestamp);
    }

    /** Whether this store supports atomic O(1) tail-leaf conditional append for durable checkpoints. */
    default boolean supportsConditionalAppend() {
        return false;
    }

    /**
     * Atomically appends {@code entries} only when {@code expectedLeafId} matches the current last
     * entry id ({@code null} only when the session has no entries yet).
     */
    default boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
        throw new UnsupportedOperationException("SessionStore does not support conditional append");
    }

    private static boolean matchesTail(List<SessionEntry> entries, String expectedLeafId) {
        if (entries == null || entries.isEmpty()) return expectedLeafId == null;
        return Objects.equals(entries.getLast().id(), expectedLeafId);
    }

    static SessionStore inMemory() {
        return new SessionStore() {
            private final ConcurrentHashMap<String, SessionHeader> headers = new ConcurrentHashMap<>();
            private final ConcurrentHashMap<String, List<SessionEntry>> data = new ConcurrentHashMap<>();
            private final ConcurrentHashMap<String, Instant> updatedAt = new ConcurrentHashMap<>();

            @Override
            public Optional<SessionHeader> loadHeader(String id) {
                return Optional.ofNullable(headers.get(Objects.requireNonNull(id, "sessionId")));
            }

            @Override
            public void writeHeader(String id, SessionHeader header) {
                Objects.requireNonNull(id, "sessionId");
                Objects.requireNonNull(header, "header");
                if (headers.putIfAbsent(id, header) == null) {
                    updatedAt.putIfAbsent(id, header.timestamp());
                }
            }

            @Override
            public void updateHeader(String id, SessionHeader header) {
                Objects.requireNonNull(id, "sessionId");
                Objects.requireNonNull(header, "header");
                headers.put(id, header);
                updatedAt.put(id, Instant.now());
            }

            @Override
            public Optional<Instant> lastUpdatedAt(String id) {
                return Optional.ofNullable(updatedAt.get(Objects.requireNonNull(id, "sessionId")));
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
            public SessionData loadSession(String id) {
                Objects.requireNonNull(id, "sessionId");
                Optional<SessionHeader> header = Optional.ofNullable(headers.get(id));
                List<SessionEntry> copy = new ArrayList<>();
                data.computeIfPresent(id, (k, list) -> {
                    copy.addAll(list);
                    return list;
                });
                return new SessionData(header, copy);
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
                    updatedAt.put(id, copy.getLast().timestamp());
                    return target;
                });
            }

            @Override
            public boolean supportsConditionalAppend() {
                return true;
            }

            @Override
            public boolean appendIfLeaf(String id, String expectedLeafId, List<? extends SessionEntry> entries) {
                Objects.requireNonNull(id, "sessionId");
                List<SessionEntry> copy = List.copyOf(Objects.requireNonNull(entries, "entries"));
                boolean[] appended = {false};
                data.compute(id, (k, list) -> {
                    if (!matchesTail(list, expectedLeafId)) return list;
                    List<SessionEntry> target = list != null ? list : new ArrayList<>();
                    target.addAll(copy);
                    if (!copy.isEmpty()) updatedAt.put(id, copy.getLast().timestamp());
                    appended[0] = true;
                    return target;
                });
                return appended[0];
            }

            @Override
            public void delete(String id) {
                Objects.requireNonNull(id, "sessionId");
                data.compute(id, (k, v) -> {
                    headers.remove(id);
                    updatedAt.remove(id);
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
