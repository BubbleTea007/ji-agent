package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Append-only tree node persisted by {@link SessionStore}. Every entry carries {@code id},
 * {@code parentId}, and {@code timestamp}, enabling non-destructive compaction, in-place
 * branching, context edits, atomic {@link SessionState.Snapshot} persistence, durable plugin state,
 * and forward-compatible {@link Unknown} nodes.
 */
public sealed interface SessionEntry
        permits SessionEntry.Message,
                SessionEntry.Checkpoint,
                SessionEntry.Compaction,
                SessionEntry.BranchSummary,
                SessionEntry.ContextEdit,
                SessionEntry.Custom,
                SessionEntry.CustomMessage,
                SessionEntry.State,
                SessionEntry.Label,
                SessionEntry.Info,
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

    record Message(String id, String parentId, Instant timestamp, io.github.bubbletea007.ji.ai.Message message)
            implements SessionEntry {
        public Message {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(message, "message");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /** Durable suspend/resume checkpoint; composes the core value object without field duplication. */
    record Checkpoint(String id, String parentId, Instant timestamp, SessionCheckpoint checkpoint)
            implements SessionEntry {
        public Checkpoint {
            Objects.requireNonNull(id, "id");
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
            SessionState.Snapshot state,
            boolean fromInterceptor)
            implements SessionEntry {
        public Compaction {
            Objects.requireNonNull(id, "id");
            summary = summary == null ? "" : summary;
            timestamp = timestamp == null ? Instant.now() : timestamp;
            details = JsonCodec.deepCopyMap(details);
        }
    }

    record BranchSummary(
            String id,
            String parentId,
            Instant timestamp,
            String fromId,
            String summary,
            Usage usage,
            Map<String, Object> details,
            boolean fromInterceptor)
            implements SessionEntry {
        public BranchSummary {
            Objects.requireNonNull(id, "id");
            summary = summary == null ? "" : summary;
            timestamp = timestamp == null ? Instant.now() : timestamp;
            details = JsonCodec.deepCopyMap(details);
        }
    }

    /** Non-destructive branch-local edit; {@code null} {@code replacement} omits the target entry from model context. */
    record ContextEdit(String id, String parentId, Instant timestamp, String targetId, List<Content> replacement)
            implements SessionEntry {
        public ContextEdit {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(targetId, "targetId");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            replacement = replacement == null ? null : List.copyOf(replacement);
        }
    }

    record Custom(String id, String parentId, Instant timestamp, String customType, Map<String, Object> data)
            implements SessionEntry {
        public Custom {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(customType, "customType");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            data = JsonCodec.deepCopyMap(data);
        }
    }

    record CustomMessage(
            String id,
            String parentId,
            Instant timestamp,
            String customType,
            List<Content> content,
            Map<String, Object> details)
            implements SessionEntry {
        public CustomMessage {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(customType, "customType");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            content = content == null ? List.of() : List.copyOf(content);
            details = JsonCodec.deepCopyMap(details);
        }
    }

    record State(String id, String parentId, Instant timestamp, SessionState.Snapshot state) implements SessionEntry {
        public State {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(state, "state");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /** Bookmark label on {@code targetId}; {@code null} {@code label} clears any prior label. */
    record Label(String id, String parentId, Instant timestamp, String targetId, String label) implements SessionEntry {
        public Label {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(targetId, "targetId");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    record Info(String id, String parentId, Instant timestamp, String name) implements SessionEntry {
        public Info {
            Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    record UsageRecord(
            String id, String parentId, Instant timestamp, String source, String provider, String modelId, Usage usage)
            implements SessionEntry {
        public UsageRecord {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(usage, "usage");
            source = source == null ? "" : source;
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /** Forward-compatible fallback preserving unrecognized entry types across reload and fork. */
    record Unknown(String rawType, String id, String parentId, Instant timestamp, Map<String, Object> extra)
            implements SessionEntry {
        public Unknown {
            if (rawType == null || rawType.isBlank()) {
                throw new IllegalArgumentException("SessionEntry requires non-blank 'type'");
            }
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("SessionEntry requires non-blank 'id'");
            }
            timestamp = timestamp == null ? Instant.now() : timestamp;
            extra = JsonCodec.deepCopyMap(extra);
        }
    }
}
