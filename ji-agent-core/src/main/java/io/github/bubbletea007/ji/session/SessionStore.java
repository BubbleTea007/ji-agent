package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Batch-oriented append-only linear persistence SPI for {@link SessionHeader}s and
 * {@link SessionEntry} journals.
 *
 * <p>Implementations only need to implement the four core batch operations:
 * {@link #loadSession(String)}, {@link #appendAll(String, List)}, {@link #delete(String)}, and
 * {@link #listIds()}. Single-item helpers ({@link #load}, {@link #loadHeader}, {@link #append})
 * delegate to them by default. Production stores that persist session metadata ({@code title},
 * {@code cwd}, {@code parentSessionId}, {@code metadata}) or support {@code SessionManager.rename}
 * on inactive sessions must also override {@link #writeHeader(String, SessionHeader)} and
 * {@link #updateHeader(String, SessionHeader)} (their default implementations are no-ops).
 */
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

    SessionData loadSession(String sessionId);

    void appendAll(String sessionId, List<? extends SessionEntry> entries);

    void delete(String sessionId);

    Set<String> listIds();

    default List<SessionEntry> load(String sessionId) {
        return loadSession(sessionId).entries();
    }

    default Optional<SessionHeader> loadHeader(String sessionId) {
        return loadSession(sessionId).header();
    }

    default void append(String sessionId, SessionEntry entry) {
        appendAll(sessionId, List.of(Objects.requireNonNull(entry, "entry")));
    }

    /**
     * Writes an initial header if absent. The default implementation is a no-op (discarding the
     * header); override this and {@link #updateHeader(String, SessionHeader)} to persist
     * {@code title}, {@code cwd}, {@code parentSessionId}, and {@code metadata}.
     */
    default void writeHeader(String sessionId, SessionHeader header) {}

    /**
     * Updates an existing header's metadata (e.g., title); defaults to {@link #writeHeader}
     * (no-op unless overridden). Required for {@code SessionManager.rename} on inactive sessions.
     */
    default void updateHeader(String sessionId, SessionHeader header) {
        writeHeader(sessionId, header);
    }

    default Optional<Instant> lastUpdatedAt(String sessionId) {
        SessionData data = loadSession(sessionId);
        if (!data.entries().isEmpty())
            return Optional.ofNullable(data.entries().getLast().timestamp());
        return data.header().map(SessionHeader::timestamp);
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

    static SessionStore inMemory() {
        return new InMemorySessionStore();
    }
}
