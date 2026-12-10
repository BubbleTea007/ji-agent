package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Append-only tree node persisted by {@link SessionStore}. Every entry carries {@code id},
 * {@code parentId}, and {@code timestamp}, enabling non-destructive compaction, in-place
 * branching, context edits, atomic {@link SessionState.Snapshot} persistence, durable plugin state,
 * and forward-compatible {@link Unknown} nodes that preserve unrecognized entry types across
 * reload and fork.
 */
@JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.PROPERTY,
        property = "type",
        visible = true,
        defaultImpl = SessionEntry.Unknown.class)
@JsonSubTypes({
    @JsonSubTypes.Type(value = SessionEntry.Message.class, name = "message"),
    @JsonSubTypes.Type(value = SessionEntry.Compaction.class, name = "compaction"),
    @JsonSubTypes.Type(value = SessionEntry.BranchSummary.class, name = "branch_summary"),
    @JsonSubTypes.Type(value = SessionEntry.ContextEdit.class, name = "context_edit"),
    @JsonSubTypes.Type(value = SessionEntry.Custom.class, name = "custom"),
    @JsonSubTypes.Type(value = SessionEntry.CustomMessage.class, name = "custom_message"),
    @JsonSubTypes.Type(value = SessionEntry.State.class, name = "state"),
    @JsonSubTypes.Type(value = SessionEntry.Label.class, name = "label"),
    @JsonSubTypes.Type(value = SessionEntry.Info.class, name = "session_info"),
    @JsonSubTypes.Type(value = SessionEntry.UsageRecord.class, name = "usage")
})
public sealed interface SessionEntry
        permits SessionEntry.Message,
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

    record Message(String id, String parentId, Instant timestamp, io.github.bubbletea007.ji.ai.Message message)
            implements SessionEntry {
        public Message {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(message, "message");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /**
     * Non-destructive compaction checkpoint; original entries remain intact in the tree. Captures
     * the full {@link SessionState.Snapshot} at the compaction boundary.
     */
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

    /**
     * Branch pointer and optional summary recorded when navigating or resetting a session branch.
     * {@code fromId} records the abandoned branch leaf (or {@code null} when none existed).
     */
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

    /**
     * Non-destructive branch-local edit to an earlier entry's model-visible content. A {@code null}
     * {@code replacement} explicitly serializes as {@code "replacement":null} and omits the target
     * entry from model context.
     */
    record ContextEdit(
            String id,
            String parentId,
            Instant timestamp,
            String targetId,
            @JsonInclude(JsonInclude.Include.ALWAYS) List<Content> replacement)
            implements SessionEntry {
        public ContextEdit {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(targetId, "targetId");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            replacement = replacement == null ? null : List.copyOf(replacement);
        }
    }

    /** Durable extension/plugin state entry; does not participate in LLM context. */
    record Custom(String id, String parentId, Instant timestamp, String customType, Map<String, Object> data)
            implements SessionEntry {
        public Custom {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(customType, "customType");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            data = JsonCodec.deepCopyMap(data);
        }
    }

    /** Extension-injected message entry that participates in LLM context. */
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

    /** Atomic persisted snapshot of {@link SessionState} (model, thinking level, base prompt, active tools). */
    record State(String id, String parentId, Instant timestamp, SessionState.Snapshot state) implements SessionEntry {
        public State {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(state, "state");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }

    /**
     * Bookmark label on {@code targetId}. A {@code null} {@code label} explicitly serializes as
     * {@code "label":null} and clears any prior label on {@code targetId}.
     */
    record Label(
            String id,
            String parentId,
            Instant timestamp,
            String targetId,
            @JsonInclude(JsonInclude.Include.ALWAYS) String label)
            implements SessionEntry {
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

    /**
     * Auxiliary model usage recorded outside main assistant messages (e.g. subagent tools,
     * external classifiers, or custom extensions) so session-level totals stay accurate.
     */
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

    /**
     * Forward-compatible fallback for unrecognized entry types written by newer SDK versions or
     * external tools. Keeps the DAG {@code parentId} chain intact and round-trips losslessly on
     * serialization and fork.
     */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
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

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static Unknown fromJson(Map<String, Object> raw) {
            if (raw == null) throw new IllegalArgumentException("SessionEntry JSON object must not be null");
            String rawType = raw.get("type") instanceof String s ? s : null;
            String id = raw.get("id") instanceof String s ? s : null;
            String parentId = raw.get("parentId") instanceof String s ? s : null;
            Instant timestamp = parseTimestamp(raw.get("timestamp"));
            Map<String, Object> extra = new LinkedHashMap<>();
            raw.forEach((k, v) -> {
                if (!"type".equals(k) && !"id".equals(k) && !"parentId".equals(k) && !"timestamp".equals(k)) {
                    extra.put(k, v);
                }
            });
            return new Unknown(rawType, id, parentId, timestamp, extra);
        }

        @JsonValue
        Map<String, Object> toJson() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", rawType);
            out.put("id", id);
            if (parentId != null) out.put("parentId", parentId);
            out.put("timestamp", timestamp);
            extra.forEach((k, v) -> {
                if (!"type".equals(k) && !"id".equals(k) && !"parentId".equals(k) && !"timestamp".equals(k)) {
                    out.put(k, v);
                }
            });
            return out;
        }

        private static Instant parseTimestamp(Object value) {
            if (value instanceof String s && !s.isBlank()) {
                try {
                    return Instant.parse(s);
                } catch (RuntimeException ignored) {
                    return java.time.OffsetDateTime.parse(s).toInstant();
                }
            }
            if (value instanceof Number n) {
                long v = n.longValue();
                return Math.abs(v) < 100_000_000_000L ? Instant.ofEpochSecond(v) : Instant.ofEpochMilli(v);
            }
            return Instant.now();
        }
    }
}
