package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * VCR-style JSONL record/replay {@link AgentInterceptor} for tool executions (symmetric with
 * {@link RecordingChatModel}).
 *
 * <p>Freezes external tool I/O (databases, HTTP APIs, MCP servers) into a deterministic JSONL
 * cassette so prompts, models, or compaction policies can be evaluated offline against identical
 * real-world snapshots.
 */
public final class RecordingTools implements AgentInterceptor {

    public enum Mode {
        /** Executes real tools and overwrites the cassette file with fresh recordings. */
        RECORD,
        /** Never executes intercepted tools; replays exclusively from the cassette file. */
        REPLAY,
        /** Replays when the cassette exists and is non-empty; otherwise records live executions. */
        AUTO
    }

    public enum MatchMode {
        /** Matches recorded tool results by normalized {@code (toolName, arguments)} SHA-256 + occurrence. */
        BY_REQUEST,
        /** Replays recorded tool results strictly in file order. */
        SEQUENTIAL
    }

    record CassetteEntry(
            String key,
            int occurrence,
            String toolName,
            Map<String, Object> arguments,
            List<Content> content,
            boolean isError,
            boolean terminating,
            Usage usage) {
        ToolResult toResult() {
            return new ToolResult(content, isError, terminating, usage, null);
        }
    }

    private final Path cassette;
    private final Mode requestedMode;
    private final Mode effectiveMode;
    private final MatchMode matchMode;
    private final Set<String> onlyTools;
    private final Set<String> excludedTools;
    private final CassetteIo.Appender appender;
    private final AtomicInteger sequentialCursor = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> occurrenceCounters = new ConcurrentHashMap<>();
    private final List<CassetteEntry> replayEntries;
    private final Map<String, ToolResult> replayByKey;

    private RecordingTools(
            Path cassette, Mode requestedMode, MatchMode matchMode, Set<String> onlyTools, Set<String> excludedTools) {
        this.cassette =
                Objects.requireNonNull(cassette, "cassette").toAbsolutePath().normalize();
        this.requestedMode = Objects.requireNonNull(requestedMode, "requestedMode");
        this.matchMode = matchMode == null ? MatchMode.BY_REQUEST : matchMode;
        this.onlyTools = onlyTools == null ? Set.of() : Set.copyOf(onlyTools);
        this.excludedTools = excludedTools == null ? Set.of() : Set.copyOf(excludedTools);
        this.effectiveMode = requestedMode == Mode.AUTO
                ? (CassetteIo.hasContent(this.cassette) ? Mode.REPLAY : Mode.RECORD)
                : requestedMode;
        this.appender = new CassetteIo.Appender(this.cassette);
        if (this.effectiveMode == Mode.REPLAY) {
            this.replayEntries = CassetteIo.load(this.cassette, CassetteEntry.class);
            Map<String, ToolResult> indexed = new LinkedHashMap<>(replayEntries.size());
            for (CassetteEntry e : replayEntries) {
                indexed.put(e.key() + "#" + e.occurrence(), e.toResult());
            }
            this.replayByKey = Map.copyOf(indexed);
        } else {
            this.replayEntries = List.of();
            this.replayByKey = Map.of();
        }
    }

    public static RecordingTools record(Path cassette) {
        return new RecordingTools(cassette, Mode.RECORD, MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools replay(Path cassette) {
        return new RecordingTools(cassette, Mode.REPLAY, MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools auto(Path cassette) {
        return new RecordingTools(cassette, Mode.AUTO, MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools of(Path cassette, Mode mode, MatchMode matchMode) {
        return new RecordingTools(cassette, mode, matchMode, Set.of(), Set.of());
    }

    public RecordingTools withMatchMode(MatchMode updated) {
        return new RecordingTools(cassette, requestedMode, updated, onlyTools, excludedTools);
    }

    /** Restricts recording/replaying to the given tool names; all other tools pass through live. */
    public RecordingTools onlyTools(String... names) {
        return new RecordingTools(
                cassette, requestedMode, matchMode, names == null ? Set.of() : Set.of(names), excludedTools);
    }

    /** Excludes the given tool names from recording/replaying so they always pass through live. */
    public RecordingTools excludeTools(String... names) {
        return new RecordingTools(
                cassette, requestedMode, matchMode, onlyTools, names == null ? Set.of() : Set.of(names));
    }

    public Mode effectiveMode() {
        return effectiveMode;
    }

    public Path cassette() {
        return cassette;
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        String name = call.toolCall().name();
        if (!shouldIntercept(name)) return next.proceed(call);

        String key = fingerprint(name, call.arguments());
        int occurrence = occurrenceCounters
                .computeIfAbsent(key, ignored -> new AtomicInteger())
                .getAndIncrement();

        if (effectiveMode == Mode.REPLAY) {
            return resolveReplay(name, key, occurrence);
        }

        ToolResult result = next.proceed(call);
        ToolResult effective = result == null ? ToolResult.text("") : result;
        appender.append(new CassetteEntry(
                key,
                occurrence,
                name,
                call.arguments(),
                effective.content(),
                effective.isError(),
                effective.terminating(),
                effective.usage()));
        return effective;
    }

    private boolean shouldIntercept(String toolName) {
        if (excludedTools.contains(toolName)) return false;
        return onlyTools.isEmpty() || onlyTools.contains(toolName);
    }

    private ToolResult resolveReplay(String toolName, String key, int occurrence) {
        if (matchMode == MatchMode.SEQUENTIAL) {
            int idx = sequentialCursor.getAndIncrement();
            if (idx >= replayEntries.size()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Tool cassette exhausted at call #" + (idx + 1) + " (" + toolName + "): " + cassette);
            }
            return replayEntries.get(idx).toResult();
        }
        ToolResult hit = replayByKey.get(key + "#" + occurrence);
        if (hit == null) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "No recorded tool result for \"" + toolName + "\" (" + key + "#" + occurrence + ") in " + cassette);
        }
        return hit;
    }

    static String fingerprint(String toolName, Map<String, Object> arguments) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("tool", toolName);
        canonical.put("arguments", arguments == null ? Map.of() : arguments);
        return CassetteIo.fingerprint(canonical);
    }
}
