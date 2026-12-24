package io.github.bubbletea007.ji.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentStream;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;

/**
 * Loads a production JSONL session transcript (from raw JSONL, file path, or {@link SessionEntry}
 * list) into offline evaluation slices and zero-side-effect tool replay interceptors.
 *
 * <p>Respects {@link SessionEntry.Compaction} projections so forked evaluations see the exact
 * effective context the model observed in production.
 */
public final class SessionReplay {

    private record Projected(String entryId, Message message, boolean compactionSummary) {}

    /** Point-in-time evaluation slice forked right before a specific user turn. */
    public record Slice(
            int userTurn, List<Message> history, Message.User userMessage, List<Message> originalTurnMessages) {
        public Slice {
            if (userTurn < 1) throw new IllegalArgumentException("userTurn must be >= 1");
            history = history == null ? List.of() : List.copyOf(history);
            Objects.requireNonNull(userMessage, "userMessage");
            originalTurnMessages = originalTurnMessages == null ? List.of() : List.copyOf(originalTurnMessages);
        }

        public Eval.Case toCase(String name, Grader... graders) {
            return Eval.Case.of(name, history, userMessage, graders);
        }

        public Eval.Case toCase(String name, String expected, Grader... graders) {
            return Eval.Case.of(name, history, userMessage, expected, graders);
        }

        /** Runs this slice against {@code agent}, preserving any multimodal blocks in {@link #userMessage()}. */
        public AgentResponse run(Agent agent) {
            Objects.requireNonNull(agent, "agent");
            try (AgentSession session = agent.newSession("replay-" + UUID.randomUUID(), history)) {
                return session.run(List.of(userMessage));
            }
        }

        /**
         * Returns a lazy {@link AgentStream} running this slice against a fresh session on
         * {@code agent}; callers must close the returned session indirectly via stream completion.
         */
        public AgentStream stream(Agent agent) {
            Objects.requireNonNull(agent, "agent");
            AgentSession session = agent.newSession("replay-" + UUID.randomUUID(), history);
            return session.stream(List.of(userMessage)).onEvent(e -> {
                if (e instanceof io.github.bubbletea007.ji.core.AgentEvent.AgentEnd) {
                    session.close();
                }
            });
        }

        /**
         * Strict offline tool replay interceptor backed by paired tool calls recorded in
         * {@link #originalTurnMessages()}. Fails fast on unrecorded calls to prevent side effects.
         */
        public AgentInterceptor toolInterceptor() {
            return buildToolInterceptor(originalTurnMessages, false);
        }

        /**
         * Hybrid tool replay interceptor backed by {@link #originalTurnMessages()}: returns
         * recorded results on matching {@code (toolName, arguments)} and delegates misses live.
         */
        public AgentInterceptor toolInterceptorWithFallback() {
            return buildToolInterceptor(originalTurnMessages, true);
        }
    }

    private final SessionHeader header;
    private final List<SessionEntry> entries;
    private final List<Projected> projected;
    private final List<Integer> userTurnIndices;

    private SessionReplay(SessionHeader header, List<SessionEntry> entries) {
        this.header = header;
        this.entries = List.copyOf(entries);
        this.projected = projectEntries(this.entries);
        List<Integer> turns = new ArrayList<>();
        for (int i = 0; i < projected.size(); i++) {
            Projected p = projected.get(i);
            if (!p.compactionSummary() && p.message() instanceof Message.User) turns.add(i);
        }
        this.userTurnIndices = List.copyOf(turns);
    }

    /** Parses a JSONL session transcript string (with or without a leading {@link SessionHeader} line). */
    public static SessionReplay fromJsonl(String jsonl) {
        Objects.requireNonNull(jsonl, "jsonl");
        SessionHeader header = null;
        List<SessionEntry> entries = new ArrayList<>();
        boolean checkedHeader = false;
        for (String line : jsonl.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (!checkedHeader) {
                checkedHeader = true;
                Map<String, Object> first = JsonCodec.readMap(trimmed);
                if (SessionHeader.TYPE.equals(first.get("type"))) {
                    header = SessionHeader.fromJson(trimmed);
                    continue;
                }
            }
            entries.add(SessionEntry.fromJson(trimmed));
        }
        return new SessionReplay(header, entries);
    }

    /** Loads a JSONL session transcript file from disk. */
    public static SessionReplay fromPath(Path path) {
        Objects.requireNonNull(path, "path");
        if (!Files.isRegularFile(path)) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Session file not found: " + path);
        }
        try {
            return fromJsonl(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading session file " + path, e);
        }
    }

    /** Wraps an in-memory list of {@link SessionEntry} records loaded from any {@code SessionStore}. */
    public static SessionReplay fromEntries(List<SessionEntry> entries) {
        return new SessionReplay(null, Objects.requireNonNull(entries, "entries"));
    }

    public Optional<SessionHeader> header() {
        return Optional.ofNullable(header);
    }

    public List<SessionEntry> entries() {
        return entries;
    }

    /** Compaction-aware visible message sequence projected from the session journal. */
    public List<Message> messages() {
        return projected.stream().map(Projected::message).toList();
    }

    public int userTurnCount() {
        return userTurnIndices.size();
    }

    /** Slices at the final user turn in the session (most common bad-case regression entry point). */
    public Slice sliceLastTurn() {
        if (userTurnIndices.isEmpty()) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Session contains no user turns to replay");
        }
        return sliceAtTurn(userTurnIndices.size());
    }

    /** Slices right before the 1-based {@code userTurn}. */
    public Slice sliceAtTurn(int userTurn) {
        if (userTurn < 1 || userTurn > userTurnIndices.size()) {
            throw new IllegalArgumentException(
                    "userTurn " + userTurn + " out of range [1, " + userTurnIndices.size() + "]");
        }
        int startIdx = userTurnIndices.get(userTurn - 1);
        int endIdx = userTurn < userTurnIndices.size() ? userTurnIndices.get(userTurn) : projected.size();
        List<Message> history = new ArrayList<>(startIdx);
        for (int i = 0; i < startIdx; i++) history.add(projected.get(i).message());
        Message.User userMessage = (Message.User) projected.get(startIdx).message();
        List<Message> turnMessages = new ArrayList<>(Math.max(0, endIdx - startIdx - 1));
        for (int i = startIdx + 1; i < endIdx; i++)
            turnMessages.add(projected.get(i).message());
        return new Slice(userTurn, history, userMessage, turnMessages);
    }

    /** Slices right before the {@link SessionEntry.Message} user entry with the given {@code entryId}. */
    public Slice sliceAtEntry(String entryId) {
        Objects.requireNonNull(entryId, "entryId");
        for (int turnIdx = 0; turnIdx < userTurnIndices.size(); turnIdx++) {
            int projectedIdx = userTurnIndices.get(turnIdx);
            if (entryId.equals(projected.get(projectedIdx).entryId())) {
                return sliceAtTurn(turnIdx + 1);
            }
        }
        throw new JiException(
                JiException.Code.INVALID_CONFIG, "No visible user entry with id '" + entryId + "' found in session");
    }

    /** Converts the final user turn into an {@link Eval.Case}. */
    public Eval.Case toCase(String name, Grader... graders) {
        return sliceLastTurn().toCase(name, graders);
    }

    /** Converts the 1-based {@code userTurn} into an {@link Eval.Case}. */
    public Eval.Case toCaseAtTurn(String name, int userTurn, Grader... graders) {
        return sliceAtTurn(userTurn).toCase(name, graders);
    }

    /**
     * Strict offline tool replay interceptor indexed across the entire session's paired tool calls.
     * Thread-safe and reusable across concurrent runs via per-run {@link RunContext} counters.
     */
    public AgentInterceptor toolInterceptor() {
        return buildToolInterceptor(messages(), false);
    }

    /** Hybrid tool replay interceptor indexed across the entire session, delegating misses live. */
    public AgentInterceptor toolInterceptorWithFallback() {
        return buildToolInterceptor(messages(), true);
    }

    private static AgentInterceptor buildToolInterceptor(List<Message> messages, boolean fallbackToLive) {
        Map<String, List<ToolResult>> recorded = indexToolResults(messages);
        RunContext.Key<ConcurrentHashMap<String, AtomicInteger>> occKey =
                RunContext.Key.local("ji.eval.sessionReplay.occ");
        return AgentInterceptor.aroundTool((call, next) -> {
            String toolName = call.toolCall().name();
            String fp = RecordingTools.fingerprint(toolName, call.arguments());
            List<ToolResult> hits = recorded.get(fp);
            if (hits != null && !hits.isEmpty()) {
                var counters = call.context().computeIfAbsent(occKey, ConcurrentHashMap::new);
                int idx = counters.computeIfAbsent(fp, ignored -> new AtomicInteger())
                        .getAndIncrement();
                if (idx < hits.size()) return hits.get(idx);
            }
            if (fallbackToLive) return next.proceed(call);
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "SessionReplay has no recorded tool result for '" + toolName + "' with arguments "
                            + JsonCodec.write(call.arguments()));
        });
    }

    private static Map<String, List<ToolResult>> indexToolResults(List<Message> messages) {
        Map<String, Content.ToolCall> callsById = new HashMap<>();
        Map<String, List<ToolResult>> byFingerprint = new LinkedHashMap<>();
        for (Message msg : messages) {
            if (msg instanceof Message.Assistant assistant) {
                for (Content.ToolCall tc : assistant.toolCalls()) {
                    callsById.put(tc.id(), tc);
                }
            } else if (msg instanceof Message.ToolResult tr) {
                Content.ToolCall matched = callsById.get(tr.toolCallId());
                if (matched == null) continue;
                String fp = RecordingTools.fingerprint(matched.name(), matched.arguments());
                ToolResult result = tr.isError()
                        ? new ToolResult(tr.content(), true, new ToolResult.Effect.None(), null, null)
                        : ToolResult.of(tr.content());
                byFingerprint.computeIfAbsent(fp, ignored -> new ArrayList<>()).add(result);
            }
        }
        Map<String, List<ToolResult>> immutable = new LinkedHashMap<>(byFingerprint.size());
        byFingerprint.forEach((k, v) -> immutable.put(k, List.copyOf(v)));
        return Map.copyOf(immutable);
    }

    private static List<Projected> projectEntries(List<SessionEntry> entries) {
        int latestCompaction = -1;
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof SessionEntry.Compaction) {
                latestCompaction = i;
                break;
            }
        }
        List<Projected> out = new ArrayList<>();
        if (latestCompaction < 0) {
            for (SessionEntry e : entries) {
                if (e instanceof SessionEntry.Message m) out.add(new Projected(e.id(), m.message(), false));
            }
            return List.copyOf(out);
        }
        SessionEntry.Compaction c = (SessionEntry.Compaction) entries.get(latestCompaction);
        if (!c.summary().isBlank()) {
            out.add(new Projected(c.id(), Compaction.summaryMessage(c.summary()), true));
        }
        boolean kept = false;
        String firstKept = c.firstKeptEntryId();
        for (int i = 0; i < latestCompaction; i++) {
            SessionEntry e = entries.get(i);
            if (!kept && firstKept != null && e.id().equals(firstKept)) kept = true;
            if (kept && e instanceof SessionEntry.Message m) {
                out.add(new Projected(e.id(), m.message(), false));
            }
        }
        for (int i = latestCompaction + 1; i < entries.size(); i++) {
            SessionEntry e = entries.get(i);
            if (e instanceof SessionEntry.Message m) {
                out.add(new Projected(e.id(), m.message(), false));
            }
        }
        return List.copyOf(out);
    }
}
