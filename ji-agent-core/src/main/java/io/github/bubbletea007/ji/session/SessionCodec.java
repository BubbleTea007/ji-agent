package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.UsageKey;

/**
 * Package-private, zero-reflection, zero-Jackson-annotation JSON codec for {@link SessionHeader}
 * and {@link SessionEntry} using exhaustive Java 21 pattern matching over {@link JsonCodec}.
 */
final class SessionCodec {
    private SessionCodec() {}

    static String writeHeader(SessionHeader h) {
        Objects.requireNonNull(h, "header");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", SessionHeader.TYPE);
        m.put("version", h.version());
        m.put("id", h.id());
        m.put("timestamp", h.timestamp().toString());
        putNonNull(m, "cwd", h.cwd());
        putNonNull(m, "parentSession", h.parentSession());
        return JsonCodec.write(m);
    }

    static SessionHeader readHeader(String json) {
        Map<String, Object> m = JsonCodec.readMap(json);
        if (!SessionHeader.TYPE.equals(m.get("type"))) {
            throw new JiException(JiException.Code.INVALID_JSON, "Not a session header");
        }
        int version = m.get("version") instanceof Number n ? n.intValue() : SessionHeader.CURRENT_VERSION;
        String id = requireString(m, "id");
        return new SessionHeader(
                version, id, parseInstant(m.get("timestamp")), str(m.get("cwd")), str(m.get("parentSession")));
    }

    static String writeEntry(SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Map<String, Object> m = new LinkedHashMap<>();
        String type = switch (entry) {
            case SessionEntry.Message ignored -> "message";
            case SessionEntry.Checkpoint ignored -> "checkpoint";
            case SessionEntry.Compaction ignored -> "compaction";
            case SessionEntry.BranchSummary ignored -> "branch_summary";
            case SessionEntry.ContextEdit ignored -> "context_edit";
            case SessionEntry.Custom ignored -> "custom";
            case SessionEntry.CustomMessage ignored -> "custom_message";
            case SessionEntry.State ignored -> "state";
            case SessionEntry.Label ignored -> "label";
            case SessionEntry.Info ignored -> "session_info";
            case SessionEntry.UsageRecord ignored -> "usage";
            case SessionEntry.Unknown u -> u.rawType();
        };
        m.put("type", type);
        m.put("id", entry.id());
        putNonNull(m, "parentId", entry.parentId());
        m.put("timestamp", entry.timestamp().toString());
        switch (entry) {
            case SessionEntry.Message e -> m.put("message", JsonCodec.encodeMessage(e.message()));
            case SessionEntry.Checkpoint e -> m.put("checkpoint", encodeSessionCheckpoint(e.checkpoint()));
            case SessionEntry.Compaction e -> {
                m.put("summary", e.summary());
                putNonNull(m, "firstKeptEntryId", e.firstKeptEntryId());
                m.put("tokensBefore", e.tokensBefore());
                putNonNull(m, "usage", JsonCodec.encodeUsage(e.usage()));
                putNonEmpty(m, "details", e.details());
                putNonNull(m, "state", encodeSnapshot(e.state()));
                m.put("fromInterceptor", e.fromInterceptor());
            }
            case SessionEntry.BranchSummary e -> {
                putNonNull(m, "fromId", e.fromId());
                m.put("summary", e.summary());
                putNonNull(m, "usage", JsonCodec.encodeUsage(e.usage()));
                putNonEmpty(m, "details", e.details());
                m.put("fromInterceptor", e.fromInterceptor());
            }
            case SessionEntry.ContextEdit e -> {
                m.put("targetId", e.targetId());
                // Explicit null tombstone omits the target entry from projected model context.
                m.put("replacement", JsonCodec.encodeContentList(e.replacement()));
            }
            case SessionEntry.Custom e -> {
                m.put("customType", e.customType());
                putNonEmpty(m, "data", e.data());
            }
            case SessionEntry.CustomMessage e -> {
                m.put("customType", e.customType());
                m.put("content", JsonCodec.encodeContentList(e.content()));
                putNonEmpty(m, "details", e.details());
            }
            case SessionEntry.State e -> m.put("state", encodeSnapshot(e.state()));
            case SessionEntry.Label e -> {
                m.put("targetId", e.targetId());
                // Explicit null tombstone clears any prior label on targetId.
                m.put("label", e.label());
            }
            case SessionEntry.Info e -> putNonNull(m, "name", e.name());
            case SessionEntry.UsageRecord e -> {
                m.put("source", e.source());
                putNonNull(m, "provider", e.provider());
                putNonNull(m, "modelId", e.modelId());
                m.put("usage", JsonCodec.encodeUsage(e.usage()));
            }
            case SessionEntry.Unknown u ->
                u.extra().forEach((k, v) -> {
                    if (!isReserved(k)) m.put(k, v);
                });
        }
        return JsonCodec.write(m);
    }

    static SessionEntry readEntry(String json) {
        Map<String, Object> m = JsonCodec.readMap(json);
        String type = str(m.get("type"));
        String id = str(m.get("id"));
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw new JiException(JiException.Code.INVALID_JSON, "SessionEntry requires non-blank 'type' and 'id'");
        }
        String parentId = str(m.get("parentId"));
        Instant ts = parseInstant(m.get("timestamp"));
        try {
            return switch (type) {
                case "message" -> {
                    Object rawMsg = m.get("message");
                    if (rawMsg == null) {
                        throw new JiException(JiException.Code.INVALID_JSON, "Missing required field: message");
                    }
                    yield new SessionEntry.Message(id, parentId, ts, JsonCodec.decodeMessage(rawMsg));
                }
                case "checkpoint" ->
                    new SessionEntry.Checkpoint(id, parentId, ts, decodeSessionCheckpoint(m.get("checkpoint")));
                case "compaction" ->
                    new SessionEntry.Compaction(
                            id,
                            parentId,
                            ts,
                            str(m.get("summary")),
                            str(m.get("firstKeptEntryId")),
                            m.get("tokensBefore") instanceof Number n ? n.intValue() : 0,
                            JsonCodec.decodeUsage(m.get("usage")),
                            asMap(m.get("details")),
                            decodeSnapshot(m.get("state")),
                            Boolean.TRUE.equals(m.get("fromInterceptor")));
                case "branch_summary" ->
                    new SessionEntry.BranchSummary(
                            id,
                            parentId,
                            ts,
                            str(m.get("fromId")),
                            str(m.get("summary")),
                            JsonCodec.decodeUsage(m.get("usage")),
                            asMap(m.get("details")),
                            Boolean.TRUE.equals(m.get("fromInterceptor")));
                case "context_edit" ->
                    new SessionEntry.ContextEdit(
                            id,
                            parentId,
                            ts,
                            requireString(m, "targetId"),
                            JsonCodec.decodeContentList(m.get("replacement")));
                case "custom" ->
                    new SessionEntry.Custom(id, parentId, ts, requireString(m, "customType"), asMap(m.get("data")));
                case "custom_message" -> {
                    List<Content> blocks = JsonCodec.decodeContentList(m.get("content"));
                    yield new SessionEntry.CustomMessage(
                            id,
                            parentId,
                            ts,
                            requireString(m, "customType"),
                            blocks == null ? List.of() : blocks,
                            asMap(m.get("details")));
                }
                case "state" -> {
                    SessionState.Snapshot snap = decodeSnapshot(m.get("state"));
                    if (snap == null) {
                        throw new JiException(JiException.Code.INVALID_JSON, "Missing required field: state");
                    }
                    yield new SessionEntry.State(id, parentId, ts, snap);
                }
                case "label" ->
                    new SessionEntry.Label(id, parentId, ts, requireString(m, "targetId"), str(m.get("label")));
                case "session_info" -> new SessionEntry.Info(id, parentId, ts, str(m.get("name")));
                case "usage" -> {
                    var usage = JsonCodec.decodeUsage(m.get("usage"));
                    if (usage == null) {
                        throw new JiException(JiException.Code.INVALID_JSON, "Missing required field: usage");
                    }
                    yield new SessionEntry.UsageRecord(
                            id,
                            parentId,
                            ts,
                            str(m.get("source")),
                            str(m.get("provider")),
                            str(m.get("modelId")),
                            usage);
                }
                default -> {
                    Map<String, Object> extra = new LinkedHashMap<>();
                    m.forEach((k, v) -> {
                        if (!isReserved(k)) extra.put(k, v);
                    });
                    yield new SessionEntry.Unknown(type, id, parentId, ts, extra);
                }
            };
        } catch (JiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Invalid SessionEntry: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> encodeSessionCheckpoint(SessionCheckpoint checkpoint) {
        List<Map<String, Object>> usageLines = new ArrayList<>();
        checkpoint
                .runUsageByKey()
                .forEach((key, usage) -> usageLines.add(JsonCodec.obj(
                        "source", key.source(),
                        "provider", key.provider(),
                        "modelId", key.modelId(),
                        "usage", JsonCodec.encodeUsage(usage))));
        Map<String, Object> decisions = new LinkedHashMap<>();
        checkpoint
                .approvalDecisions()
                .forEach((id, decision) -> decisions.put(
                        id,
                        switch (decision) {
                            case Approval.Decision.Approved approved ->
                                JsonCodec.obj("kind", "approved", "modifiedArguments", approved.modifiedArguments());
                            case Approval.Decision.Denied denied ->
                                JsonCodec.obj(
                                        "kind", "denied", "reason", denied.reason(), "terminate", denied.terminate());
                        }));
        return JsonCodec.obj(
                "logicalRunId", checkpoint.logicalRunId(),
                "phase", checkpoint.phase().name(),
                "turn", checkpoint.turn(),
                "handoffs", checkpoint.handoffs(),
                "runUsageByKey", usageLines,
                "approvalDecisions", decisions,
                "metadata", checkpoint.metadata());
    }

    private static SessionCheckpoint decodeSessionCheckpoint(Object raw) {
        Map<String, Object> m = asMap(raw);
        if (m == null) {
            throw new JiException(JiException.Code.INVALID_JSON, "Missing required object: checkpoint");
        }
        String phase = str(m.get("phase"));
        SessionCheckpoint.Phase parsedPhase;
        try {
            parsedPhase = phase == null
                    ? SessionCheckpoint.Phase.SUSPENDED
                    : SessionCheckpoint.Phase.valueOf(phase.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Unknown checkpoint phase: " + phase, e);
        }
        Map<UsageKey, Usage> usage = new LinkedHashMap<>();
        if (m.get("runUsageByKey") instanceof List<?> lines) {
            for (Object line : lines) {
                Map<String, Object> entry = asMap(line);
                if (entry == null) continue;
                Usage value = JsonCodec.decodeUsage(entry.get("usage"));
                if (value == null) continue;
                usage.put(
                        new UsageKey(str(entry.get("source")), str(entry.get("provider")), str(entry.get("modelId"))),
                        value);
            }
        }
        Map<String, Approval.Decision> decisions = new LinkedHashMap<>();
        Map<String, Object> rawDecisions = asMap(m.get("approvalDecisions"));
        if (rawDecisions != null) {
            rawDecisions.forEach((id, value) -> {
                Map<String, Object> entry = asMap(value);
                if (entry == null) return;
                String kind = str(entry.get("kind"));
                if ("approved".equals(kind)) {
                    decisions.put(id, new Approval.Decision.Approved(asMap(entry.get("modifiedArguments"))));
                } else if ("denied".equals(kind)) {
                    decisions.put(
                            id,
                            new Approval.Decision.Denied(
                                    str(entry.get("reason")), Boolean.TRUE.equals(entry.get("terminate"))));
                }
            });
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        Map<String, Object> rawMetadata = asMap(m.get("metadata"));
        if (rawMetadata != null) {
            rawMetadata.forEach((key, value) -> {
                if (value != null) metadata.put(key, String.valueOf(value));
            });
        }
        return new SessionCheckpoint(
                str(m.get("logicalRunId")),
                parsedPhase,
                m.get("turn") instanceof Number n ? n.intValue() : 0,
                m.get("handoffs") instanceof Number n ? n.intValue() : 0,
                usage,
                decisions,
                metadata);
    }

    private static Map<String, Object> encodeSnapshot(SessionState.Snapshot s) {
        if (s == null) return null;
        return JsonCodec.obj(
                "provider", s.provider(),
                "modelId", s.modelId(),
                "thinkingLevel",
                        s.thinkingLevel() == null ? null : s.thinkingLevel().json(),
                "systemPrompt", s.systemPrompt(),
                "activeTools", s.activeTools() == null ? null : List.copyOf(s.activeTools()),
                "activeAgent", s.activeAgent());
    }

    private static SessionState.Snapshot decodeSnapshot(Object raw) {
        if (raw == null) return null;
        Map<String, Object> m = asMap(raw);
        if (m == null) {
            throw new JiException(JiException.Code.INVALID_JSON, "Expected JSON object for SessionState.Snapshot");
        }
        String tl = str(m.get("thinkingLevel"));
        ThinkingLevel level = (tl == null || tl.isBlank()) ? null : ThinkingLevel.from(tl);
        Set<String> activeTools = null;
        if (m.get("activeTools") instanceof List<?> list) {
            Set<String> parsed = new LinkedHashSet<>();
            for (Object item : list) if (item != null) parsed.add(String.valueOf(item));
            activeTools = Set.copyOf(parsed);
        }
        return new SessionState.Snapshot(
                str(m.get("provider")),
                str(m.get("modelId")),
                level,
                str(m.get("systemPrompt")),
                activeTools,
                str(m.get("activeAgent")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String requireString(Map<String, Object> m, String key) {
        String s = str(m.get(key));
        if (s == null || s.isBlank()) {
            throw new JiException(JiException.Code.INVALID_JSON, "Missing required string field: " + key);
        }
        return s;
    }

    private static String str(Object v) {
        return v instanceof String s ? s : null;
    }

    private static boolean isReserved(String key) {
        return "type".equals(key) || "id".equals(key) || "parentId".equals(key) || "timestamp".equals(key);
    }

    private static void putNonNull(Map<String, Object> m, String key, Object value) {
        if (value != null) m.put(key, value);
    }

    private static void putNonEmpty(Map<String, Object> m, String key, Map<String, Object> value) {
        if (value != null && !value.isEmpty()) m.put(key, value);
    }

    private static Instant parseInstant(Object value) {
        if (value == null) return Instant.now();
        if (value instanceof String s) {
            if (s.isBlank()) {
                throw new JiException(JiException.Code.INVALID_JSON, "Invalid blank timestamp");
            }
            try {
                return Instant.parse(s);
            } catch (RuntimeException ignored) {
                try {
                    return OffsetDateTime.parse(s).toInstant();
                } catch (RuntimeException e) {
                    throw new JiException(JiException.Code.INVALID_JSON, "Invalid timestamp: " + s, e);
                }
            }
        }
        if (value instanceof Number n) {
            long v = n.longValue();
            return Math.abs(v) < 100_000_000_000L ? Instant.ofEpochSecond(v) : Instant.ofEpochMilli(v);
        }
        throw new JiException(JiException.Code.INVALID_JSON, "Invalid timestamp value: " + value);
    }
}
