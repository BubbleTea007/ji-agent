package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.Objects;

/**
 * File-level metadata header persisted as the first record of a session journal (independent of
 * the {@link SessionEntry} tree so it never pollutes tree navigation or context projection).
 */
public record SessionHeader(int version, String id, Instant timestamp, String cwd, String parentSession) {
    public static final String TYPE = "session";
    public static final int CURRENT_VERSION = 1;

    public SessionHeader {
        if (version <= 0) version = CURRENT_VERSION;
        Objects.requireNonNull(id, "id");
        timestamp = timestamp == null ? Instant.now() : timestamp;
    }

    public static SessionHeader create(String id, String cwd, String parentSession) {
        return new SessionHeader(CURRENT_VERSION, id, Instant.now(), cwd, parentSession);
    }

    public String toJson() {
        return SessionCodec.writeHeader(this);
    }

    public static SessionHeader fromJson(String json) {
        return SessionCodec.readHeader(json);
    }
}
