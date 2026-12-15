package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Append-only persistent storage SPI for {@link SessionHeader}s and {@link SessionEntry} trees. */
public interface SessionStore {
    /** Header and entries loaded together so callers can avoid duplicate full scans. */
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

    /**
     * Loads the header and entries in one logical read. Stores that can scan a single file should
     * override this to avoid calling {@link #loadHeader(String)} and {@link #load(String)} twice.
     */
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

    default void writeHeader(String sessionId, SessionHeader header) {}

    /**
     * Returns the last-modified timestamp for {@code sessionId} without forcing a full entry scan
     * when the backing store can answer in O(1) (for example via file mtime).
     */
    default Optional<Instant> lastUpdatedAt(String sessionId) {
        List<SessionEntry> entries = load(sessionId);
        if (!entries.isEmpty()) return Optional.ofNullable(entries.getLast().timestamp());
        return loadHeader(sessionId).map(SessionHeader::timestamp);
    }

    /**
     * Whether this store can atomically append only when {@code expectedLeafId} is still a
     * childless leaf. Stores returning {@code false} must not be used for durable suspend/resume.
     */
    default boolean supportsConditionalAppend() {
        return false;
    }

    /**
     * Atomically appends {@code entries} only when {@code expectedLeafId} is a childless leaf in
     * the active session tree. A {@code null} expected leaf is valid only for an empty session (no
     * entries; a header is not an entry). This is a branch-local conditional append: it does not
     * provide a cross-branch or cross-host single-writer lease.
     *
     * @return {@code true} when appended, {@code false} when the expected leaf is stale
     * @throws UnsupportedOperationException when {@link #supportsConditionalAppend()} is false
     */
    default boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
        throw new UnsupportedOperationException("SessionStore does not support conditional append");
    }

    /** Whether this store can fence concurrent writers across hosts. JSONL is single-host only. */
    default boolean leaseSupported() {
        return false;
    }

    private static boolean isChildlessLeaf(List<SessionEntry> entries, String expectedLeafId) {
        if (entries == null || entries.isEmpty()) return expectedLeafId == null;
        if (expectedLeafId == null) return false;
        boolean found = false;
        for (SessionEntry entry : entries) {
            if (expectedLeafId.equals(entry.id())) found = true;
            if (expectedLeafId.equals(entry.parentId())) return false;
        }
        return found;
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
                    if (!isChildlessLeaf(list, expectedLeafId)) return list;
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
