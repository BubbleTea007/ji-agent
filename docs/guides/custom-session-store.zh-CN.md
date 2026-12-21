# 自定义数据库 / Redis 会话存储 (`SessionStore`)

[English](custom-session-store.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

`ji-agent` 默认提供两套开箱即用的存储实现：
* **`SessionStore.inMemory()`**（`ji-agent-core`）：线程安全内存存储，适合单元测试与原型验证；
* **`JsonlSessionStore`**（`ji-session-jsonl` 或 `ji-agent` 全家桶）：带崩溃尾行自愈的本地 JSONL 文件存储，适合 CLI、IDE 插件与单机应用。

在**多实例无状态微服务（Kubernetes 多 Pod）**生产环境中，你应当把会话持久化到 **PostgreSQL / MySQL** 或 **Redis**。得益于 `SessionHeader` 与 `SessionEntry` 内置了零反射、向前兼容的 `.toJson()` 与 `.fromJson(...)` 方法，只需约 60 行标准 JDBC 代码即可写完一套支持跨 Pod 断点审批的数据库存储！

---

## 1. `SessionStore` 接口契约一览

| 方法 | 是否必选 | 职责说明 |
|---|---|---|
| `loadSession(sessionId)`（或 `loadHeader` + `load`） | **必选** | 一次逻辑读取返回 `SessionHeader` 与按写入顺序排列的 `List<SessionEntry>` |
| `append` / `appendAll` | **必选** | 按顺序追加一条或多条会话日志记录 |
| `writeHeader` / `updateHeader` | 推荐实现 | 保存或更新会话标题（`title`）、分叉父节点、自定义 `metadata` |
| `delete(sessionId)` / `listIds()` | **必选** | 删除会话或列出会话 ID |
| `supportsConditionalAppend()` + `appendIfLeaf(id, expectedLeafId, entries)` | **使用 `Approval.durable()` 时必选** | 原子乐观锁追加：**仅当**当前最后一条记录 ID 等于 `expectedLeafId`（空会话时为 `null`）时才写入并返回 `true`，防止两个 Pod 重复认领同一个审批恢复请求 |

---

## 2. 关系型数据库表结构（以 PostgreSQL 为例，MySQL 同理）

只需两张极简表：`ji_sessions`（存 Header JSON 与当前尾部 `leaf_entry_id` 用于 O(1) 乐观锁校验）和 `ji_session_entries`（只追加不修改的线性流水表）：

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

## 3. 完整可落地的 `JdbcSessionStore` 实现代码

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
            throw new IllegalStateException("写入会话头失败: " + sessionId, e);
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
            throw new IllegalStateException("更新会话头失败: " + sessionId, e);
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
            throw new IllegalStateException("读取会话失败: " + sessionId, e);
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
            throw new IllegalStateException("追加会话记录失败: " + sessionId, e);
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
                // 基于 leaf_entry_id 的行级原子乐观锁更新：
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
                        return false; // 已被其他实例抢先推进，安全拒绝重复写入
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
            throw new IllegalStateException("条件追加会话记录失败: " + sessionId, e);
        }
    }

    @Override
    public void delete(String sessionId) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM ji_sessions WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除会话失败: " + sessionId, e);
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
            throw new IllegalStateException("列出会话失败", e);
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

### 在 Spring Boot 中一键接管

只要在容器中注册 `@Bean SessionStore`（同时去掉 `application.yml` 中的 `ji.session.dir`），`ji-spring-boot-starter` 就会自动基于你的 `JdbcSessionStore` 装配全局 `SessionManager`，无需引入 `ji-agent` 模块！

```java
@Bean
public SessionStore sessionStore(DataSource dataSource) {
    return new JdbcSessionStore(dataSource);
}
```

> **多实例无粘性负载均衡提示**：`SessionManager` 默认在 JVM 内存中缓存已打开的空闲会话。若你的网关不做 Sticky Session（同一会话下一轮 HTTP 请求可能打到另一台 Pod），只需在每次 HTTP 请求处理完毕的 `finally` 中调用一次 `sessions.evictIfIdle(sessionId)`，即可让任意 Pod 每次都从数据库读取最新已提交流水！

---

## 4. Redis 存储实现思路

如果使用 Redis 保存带 TTL 过期时间的热点对话：
* `ji:session:{id}:header`（String）：存储 `header.toJson()`；
* `ji:session:{id}:entries`（List）：使用 `RPUSH` 追加 `entry.toJson()`，读取时 `LRANGE 0 -1`；
* `ji:session:{id}:leaf`（String）：配合 6 行 Redis Lua 脚本校验当前 `leaf` 等于 `expectedLeafId` 时原子执行 `RPUSH` + 更新 `leaf`，即可原生支持 `appendIfLeaf`。

---

**← 上一篇：** [大模型厂商接入、企业网关与容错路由](model-providers.zh-CN.md) · **下一篇 →** [人机协同审批实战 (`Approval`)](human-in-the-loop.zh-CN.md)
