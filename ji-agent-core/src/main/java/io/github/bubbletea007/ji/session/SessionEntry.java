package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Append-only linear journal entry persisted by {@link SessionStore}.
 *
 * <p>Deliberately constrained to six orthogonal variants: conversation {@link Message}, durable
 * control-plane {@link Checkpoint}, non-destructive {@link Compaction}, atomic {@link State}
 * snapshot, external {@link UsageRecord}, and forward-compatible {@link Unknown}.
 */
public sealed interface SessionEntry
        permits SessionEntry.Message,
                SessionEntry.Checkpoint,
                SessionEntry.Compaction,
                SessionEntry.State,
                SessionEntry.UsageRecord,
                SessionEntry.Unknown {

    String id();

    String parentId();

    Instant timestamp();

    default String toJson() {
        return SessionCodec.writeEntry(this);
    }

    static SessionEntry fromJson(String json) {
        return SessionCodec.readEntry(json);
    }

    /**
     * Projects the linear conversation message list from {@code entries}, honoring the latest
     * {@link Compaction} boundary without duplicating compaction semantics in downstream modules.
     */
    static List<io.github.bubbletea007.ji.ai.Message> projectMessages(List<SessionEntry> entries) {
        return new SessionTape(entries).projectMessages();
    }

    private static String requireId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("SessionEntry id must be non-blank");
        return id;
    }

    record Message(String id, String parentId, Instant timestamp, io.github.bubbletea007.ji.ai.Message message)
            implements SessionEntry {
        public Message {
            requireId(id);
            Objects.requireNonNull(message, "message");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /** Durable suspend/resume checkpoint; composes the core value object without field duplication. */
    record Checkpoint(String id, String parentId, Instant timestamp, SessionCheckpoint checkpoint)
            implements SessionEntry {
        public Checkpoint {
            requireId(id);
            Objects.requireNonNull(checkpoint, "checkpoint");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    record Compaction(
            String id,
            String parentId,
            Instant timestamp,
            String summary,
            String firstKeptEntryId,
            int tokensBefore,
            Usage usage,
            Map<String, Object> details,
            SessionState.Snapshot state)
            implements SessionEntry {
        public Compaction {
            requireId(id);
            summary = summary == null ? "" : summary;
            timestamp = timestamp == null ? Instant.now() : timestamp;
            details = JsonCodec.deepCopyMap(details);
        }
    }

    record State(String id, String parentId, Instant timestamp, SessionState.Snapshot state) implements SessionEntry {
        public State {
            requireId(id);
            Objects.requireNonNull(state, "state");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    record UsageRecord(
            String id, String parentId, Instant timestamp, String source, String provider, String modelId, Usage usage)
            implements SessionEntry {
        public UsageRecord {
            requireId(id);
            Objects.requireNonNull(usage, "usage");
            source = source == null ? "" : source;
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /** Forward-compatible fallback preserving unrecognized or legacy entry types across reload and fork. */
    record Unknown(String rawType, String id, String parentId, Instant timestamp, Map<String, Object> extra)
            implements SessionEntry {
        public Unknown {
            if (rawType == null || rawType.isBlank()) {
                throw new IllegalArgumentException("SessionEntry requires non-blank 'type'");
            }
            requireId(id);
            timestamp = timestamp == null ? Instant.now() : timestamp;
            extra = JsonCodec.deepCopyMap(extra);
        }
    }
}
