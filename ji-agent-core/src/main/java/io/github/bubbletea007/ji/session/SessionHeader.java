package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.Map;

import io.github.bubbletea007.ji.ai.JsonCodec;

/**
 * File-level metadata header persisted as the first record of a session journal, enabling O(1)
 * session listing (title, cwd, lineage, custom metadata) without scanning message entries.
 */
public record SessionHeader(
        int version,
        String id,
        Instant timestamp,
        String cwd,
        String parentSession,
        String parentEntryId,
        String title,
        Map<String, Object> metadata) {
    public static final String TYPE = "session";
    public static final int CURRENT_VERSION = 1;

    public SessionHeader {
        if (version <= 0) version = CURRENT_VERSION;
        if (id == null || id.isBlank()) throw new IllegalArgumentException("SessionHeader id must be non-blank");
        timestamp = timestamp == null ? Instant.now() : timestamp;
        metadata = JsonCodec.deepCopyMap(metadata);
    }

    public SessionHeader(int version, String id, Instant timestamp, String cwd, String parentSession) {
        this(version, id, timestamp, cwd, parentSession, null, null, Map.of());
    }

    public static SessionHeader create(String id, String cwd, String parentSession) {
        return new SessionHeader(CURRENT_VERSION, id, Instant.now(), cwd, parentSession, null, null, Map.of());
    }

    public static SessionHeader create(String id, String cwd, String parentSession, String parentEntryId) {
        return new SessionHeader(CURRENT_VERSION, id, Instant.now(), cwd, parentSession, parentEntryId, null, Map.of());
    }

    public SessionHeader withTitle(String updatedTitle) {
        return new SessionHeader(version, id, timestamp, cwd, parentSession, parentEntryId, updatedTitle, metadata);
    }

    public SessionHeader withMetadata(Map<String, Object> updatedMetadata) {
        return new SessionHeader(version, id, timestamp, cwd, parentSession, parentEntryId, title, updatedMetadata);
    }

    public String toJson() {
        return SessionCodec.writeHeader(this);
    }

    public static SessionHeader fromJson(String json) {
        return SessionCodec.readHeader(json);
    }
}
