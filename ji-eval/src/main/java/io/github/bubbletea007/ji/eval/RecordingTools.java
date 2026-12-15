package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * VCR-style JSONL record/replay {@link AgentInterceptor} for tool executions (symmetric with
 * {@link RecordingChatModel}).
 */
public final class RecordingTools implements AgentInterceptor {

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
            return new ToolResult(
                    content,
                    isError,
                    terminating ? new ToolResult.Effect.Terminate() : new ToolResult.Effect.None(),
                    usage,
                    null);
        }

        Map<String, Object> toMap() {
            return JsonCodec.obj(
                    "key", key,
                    "occurrence", occurrence,
                    "toolName", toolName,
                    "arguments", arguments,
                    "content", JsonCodec.encodeContentList(content),
                    "isError", isError,
                    "terminating", terminating,
                    "usage", JsonCodec.encodeUsage(usage));
        }

        @SuppressWarnings("unchecked")
        static CassetteEntry fromMap(Map<String, Object> m) {
            String key = m.get("key") instanceof String s ? s : "";
            int occ = m.get("occurrence") instanceof Number n ? n.intValue() : 0;
            String tool = m.get("toolName") instanceof String s ? s : "";
            Map<String, Object> args =
                    m.get("arguments") instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
            List<Content> blocks = JsonCodec.decodeContentList(m.get("content"));
            return new CassetteEntry(
                    key,
                    occ,
                    tool,
                    args,
                    blocks == null ? List.of() : blocks,
                    Boolean.TRUE.equals(m.get("isError")),
                    Boolean.TRUE.equals(m.get("terminating")),
                    JsonCodec.decodeUsage(m.get("usage")));
        }
    }

    private final Path cassette;
    private final Vcr.Mode requestedMode;
    private final Vcr.Mode effectiveMode;
    private final Vcr.MatchMode matchMode;
    private final Set<String> onlyTools;
    private final Set<String> excludedTools;
    private final VcrEngine<CassetteEntry, ToolResult> engine;

    private RecordingTools(
            Path cassette,
            Vcr.Mode requestedMode,
            Vcr.MatchMode matchMode,
            Set<String> onlyTools,
            Set<String> excludedTools) {
        this.cassette =
                Objects.requireNonNull(cassette, "cassette").toAbsolutePath().normalize();
        this.requestedMode = Objects.requireNonNull(requestedMode, "requestedMode");
        this.matchMode = matchMode == null ? Vcr.MatchMode.BY_REQUEST : matchMode;
        this.onlyTools = onlyTools == null ? Set.of() : Set.copyOf(onlyTools);
        this.excludedTools = excludedTools == null ? Set.of() : Set.copyOf(excludedTools);
        this.effectiveMode = requestedMode == Vcr.Mode.AUTO
                ? (CassetteIo.hasContent(this.cassette) ? Vcr.Mode.REPLAY : Vcr.Mode.RECORD)
                : requestedMode;
        this.engine = new VcrEngine<>(
                this.cassette,
                this.effectiveMode == Vcr.Mode.REPLAY,
                this.matchMode == Vcr.MatchMode.SEQUENTIAL,
                CassetteEntry::fromMap,
                CassetteEntry::toMap,
                CassetteEntry::key,
                CassetteEntry::occurrence,
                CassetteEntry::toResult);
    }

    public static RecordingTools record(Path cassette) {
        return new RecordingTools(cassette, Vcr.Mode.RECORD, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools replay(Path cassette) {
        return new RecordingTools(cassette, Vcr.Mode.REPLAY, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools auto(Path cassette) {
        return new RecordingTools(cassette, Vcr.Mode.AUTO, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of());
    }

    public static RecordingTools of(Path cassette, Vcr.Mode mode, Vcr.MatchMode matchMode) {
        return new RecordingTools(cassette, mode, matchMode, Set.of(), Set.of());
    }

    public RecordingTools withMatchMode(Vcr.MatchMode updated) {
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

    public Vcr.Mode effectiveMode() {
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
        int occurrence = engine.nextOccurrence(key);

        if (engine.isReplay()) {
            return engine.resolveReplay(name, key, occurrence);
        }

        ToolResult result = next.proceed(call);
        ToolResult effective = result == null ? ToolResult.text("") : result;
        engine.record(new CassetteEntry(
                key,
                occurrence,
                name,
                call.arguments(),
                effective.content(),
                effective.isError(),
                effective.effect() instanceof ToolResult.Effect.Terminate,
                effective.usage()));
        return effective;
    }

    private boolean shouldIntercept(String toolName) {
        if (excludedTools.contains(toolName)) return false;
        return onlyTools.isEmpty() || onlyTools.contains(toolName);
    }

    static String fingerprint(String toolName, Map<String, Object> arguments) {
        return CassetteIo.fingerprint(
                JsonCodec.obj("tool", toolName, "arguments", arguments == null ? Map.of() : arguments));
    }
}
