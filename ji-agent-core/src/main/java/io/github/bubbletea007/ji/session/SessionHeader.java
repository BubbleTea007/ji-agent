package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * File-level metadata header persisted as the first record of a session journal (independent of
 * the {@link SessionEntry} tree so it never pollutes tree navigation or context projection).
 *
 * <p>Serializes with a {@code "type": "session"} discriminator managed by Jackson without exposing
 * a redundant {@code type} record component in Java.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes(@JsonSubTypes.Type(value = SessionHeader.class, name = SessionHeader.TYPE))
@JsonTypeName(SessionHeader.TYPE)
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
}
