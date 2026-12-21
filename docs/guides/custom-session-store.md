# Custom Database / Redis `SessionStore`

**English** | [简体中文](custom-session-store.zh-CN.md) | [Docs Home](../README.md)

Out of the box, `ji-agent` ships:
* **`SessionStore.inMemory()`** (`ji-agent-core`) — concurrent in-memory store for tests and single-node prototypes
* **`JsonlSessionStore`** (`ji-session-jsonl` or `ji-agent` umbrella) — crash-healing local JSONL file store for CLIs, desktop apps, and single-host services

For **stateless multi-pod microservices**, you should persist sessions in your database (**PostgreSQL / MySQL**) or **Redis** by implementing the `SessionStore` SPI. Because `SessionHeader` and `SessionEntry` provide built-in, zero-reflection `.toJson()` and `.fromJson(...)` methods, a complete transactional database store takes ~60 lines of plain JDBC.

---

## 1. The `SessionStore` Contract

| Method | Required? | Purpose |
|---|---|---|
| `loadSession(sessionId)` (or `loadHeader` + `load`) | **Yes** | Load `SessionHeader` + ordered `List<SessionEntry>` in one logical read |
| `append(sessionId, entry)` / `appendAll(sessionId, entries)` | **Yes** | Append new journal entries in order |
| `writeHeader` / `updateHeader` | Recommended | Persist session metadata (`title`, `cwd`, `parentSession`, `metadata`) |
| `delete(sessionId)` / `listIds()` | **Yes** | Delete a session or list known session IDs |
| `supportsConditionalAppend()` + `appendIfLeaf(id, expectedLeafId, entries)` | **Required for `Approval.durable()`** | Atomic CAS append: succeed **only** if the current last entry ID equals `expectedLeafId` (`null` when empty) |

---

## 2. Relational Database Schema (PostgreSQL / MySQL)

Use two simple tables: `ji_sessions` (stores the header JSON + current `leaf_entry_id` for O(1) optimistic locking) and `ji_session_entries` (append-only journal rows):

```sql
CREATE TABLE ji_sessions (
    session_id    VARCHAR(128) PRIMARY KEY,
    header_json   TEXT,
    leaf_entry_id VARCHAR(128),
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE ji_session_entries (
    session_id VARCHAR(128) NOT NULL REFERENCES ji_sessions(session_id) ON DELETE CASCADE,
    seq        BIGSERIAL PRIMARY KEY,
    entry_id   VARCHAR(128) NOT NULL,
    entry_json TEXT         NOT NULL
);

CREATE INDEX idx_ji_entries_session_seq ON ji_session_entries (session_id, seq);
```

---

## 3. Complete JDBC `SessionStore` Implementation (Supports Durable Checkpoints)

```java
package com.example.persistence;

import java.sql.*;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionStore;

public final class JdbcSessionStore implements SessionStore {
    private final DataSource dataSource;

    public JdbcSessionStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public void writeHeader(String sessionId, SessionHeader header) {
        String sql = """
                INSERT INTO ji_sessions (session_id, header_json, leaf_entry_id, updated_at)
                VALUES (?, ?, NULL, ?)
                ON CONFLICT (session_id) DO UPDATE
                SET header_json = COALESCE(ji_sessions.header_json, EXCLUDED.header_json)
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, header.toJson());
            ps.setObject(3, Timestamp.from(header.timestamp()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write header for " + sessionId, e);
        }
    }

    @Override
    public void updateHeader(String sessionId, SessionHeader header) {
        String sql = """
                INSERT INTO ji_sessions (session_id, header_json, leaf_entry_id, updated_at)
                VALUES (?, ?, NULL, ?)
                ON CONFLICT (session_id) DO UPDATE
                SET header_json = EXCLUDED.header_json, updated_at = EXCLUDED.updated_at
                """;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, header.toJson());
            ps.setObject(3, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update header for " + sessionId, e);
        }
    }

    @Override
    public SessionData loadSession(String sessionId) {
        Optional<SessionHeader> header = Optional.empty();
        List<SessionEntry> entries = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT header_json FROM ji_sessions WHERE session_id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getString(1) != null) {
                        header = Optional.of(SessionHeader.fromJson(rs.getString(1)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT entry_json FROM ji_session_entries WHERE session_id = ? ORDER BY seq ASC")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        entries.add(SessionEntry.fromJson(rs.getString(1)));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load session " + sessionId, e);
        }
        return new SessionData(header, entries);
    }

    @Override
    public List<SessionEntry> load(String sessionId) {
        return loadSession(sessionId).entries();
    }

    @Override
    public void append(String sessionId, SessionEntry entry) {
        appendAll(sessionId, List.of(entry));
    }

    @Override
    public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        if (entries.isEmpty()) return;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                ensureSessionRow(c, sessionId);
                insertEntries(c, sessionId, entries);
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE ji_sessions SET leaf_entry_id = ?, updated_at = ? WHERE session_id = ?")) {
                    ps.setString(1, entries.getLast().id());
                    ps.setObject(2, Timestamp.from(entries.getLast().timestamp()));
                    ps.setString(3, sessionId);
                    ps.executeUpdate();
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to append entries for " + sessionId, e);
        }
    }

    @Override
    public boolean supportsConditionalAppend() {
        return true;
    }

    @Override
    public boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
        if (entries.isEmpty()) return true;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (expectedLeafId == null) {
                    ensureSessionRow(c, sessionId);
                }
                // Atomic row-level CAS check on leaf_entry_id:
                String casSql = expectedLeafId == null
                        ? "UPDATE ji_sessions SET leaf_entry_id = ?, updated_at = ? WHERE session_id = ? AND leaf_entry_id IS NULL"
                        : "UPDATE ji_sessions SET leaf_entry_id = ?, updated_at = ? WHERE session_id = ? AND leaf_entry_id = ?";
                try (PreparedStatement ps = c.prepareStatement(casSql)) {
                    ps.setString(1, entries.getLast().id());
                    ps.setObject(2, Timestamp.from(entries.getLast().timestamp()));
                    ps.setString(3, sessionId);
                    if (expectedLeafId != null) ps.setString(4, expectedLeafId);
                    if (ps.executeUpdate() == 0) {
                        c.rollback();
                        return false; // Another pod already advanced this session!
                    }
                }
                insertEntries(c, sessionId, entries);
                c.commit();
                return true;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Conditional append failed for " + sessionId, e);
        }
    }

    @Override
    public void delete(String sessionId) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM ji_sessions WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete session " + sessionId, e);
        }
    }

    @Override
    public Set<String> listIds() {
        Set<String> ids = new LinkedHashSet<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT session_id FROM ji_sessions");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) ids.add(rs.getString(1));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list sessions", e);
        }
        return Set.copyOf(ids);
    }

    private static void ensureSessionRow(Connection c, String sessionId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ji_sessions (session_id, header_json, leaf_entry_id, updated_at)
                VALUES (?, NULL, NULL, ?)
                ON CONFLICT (session_id) DO NOTHING
                """)) {
            ps.setString(1, sessionId);
            ps.setObject(2, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    private static void insertEntries(Connection c, String sessionId, List<? extends SessionEntry> entries)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ji_session_entries (session_id, entry_id, entry_json) VALUES (?, ?, ?)")) {
            for (SessionEntry entry : entries) {
                ps.setString(1, sessionId);
                ps.setString(2, entry.id());
                ps.setString(3, entry.toJson());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
}
```

### Registering in Spring Boot

Expose your store as a `@Bean SessionStore` (and omit `ji.session.dir` from `application.yml`). `ji-spring-boot-starter` automatically detects your `SessionStore` bean and wires the singleton `SessionManager` around it!

```java
@Bean
public SessionStore sessionStore(DataSource dataSource) {
    return new JdbcSessionStore(dataSource);
}
```

> **Multi-pod cache note**: `SessionManager` caches active `AgentSession` instances in JVM memory while running. In a load-balanced stateless HTTP cluster without sticky sessions, call `sessions.evictIfIdle(sessionId)` after each HTTP request completes so the next request on any pod reloads the latest committed journal cleanly from your `JdbcSessionStore`!

---

## 4. Implementing `SessionStore` on Redis

If you store active conversations in Redis with TTL expiration:
* Store the header string at `ji:session:{id}:header` (`SET` / `GET` with `SessionHeader.toJson()`).
* Store entries in a Redis List at `ji:session:{id}:entries` (`RPUSH` / `LRANGE 0 -1` with `SessionEntry.toJson()`).
* Implement `appendIfLeaf` using a 6-line Redis Lua script (`LINDEX key -1`, parse or compare a companion `ji:session:{id}:leaf` key, and `RPUSH` atomically).

---

**← Previous:** [Model Providers, Gateways & Failover](model-providers.md) · **Next →** [Human-in-the-Loop Approvals](human-in-the-loop.md)
