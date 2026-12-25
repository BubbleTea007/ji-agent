package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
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
            ToolResult.Effect effect,
            Usage usage,
            Object details) {
        ToolResult toResult() {
            return new ToolResult(content, isError, effect, usage, details);
        }

        Map<String, Object> toMap() {
            String effectType = switch (effect) {
                case ToolResult.Effect.None ignored -> "none";
                case ToolResult.Effect.Terminate ignored -> "terminate";
                case ToolResult.Effect.Suspend ignored -> "suspend";
                case ToolResult.Effect.Handoff ignored ->
                    throw new JiException(
                            JiException.Code.INVALID_CONFIG,
                            "RecordingTools cannot serialize ToolResult.Effect.Handoff for tool '" + toolName + "'");
            };
            Object safeDetails = null;
            if (details != null) {
                try {
                    JsonCodec.write(details);
                    safeDetails = details;
                } catch (RuntimeException ignored) {
                    safeDetails = null;
                }
            }
            Map<String, String> suspendMeta = effect instanceof ToolResult.Effect.Suspend s
                            && !s.metadata().isEmpty()
                    ? s.metadata()
                    : null;
            return JsonCodec.obj(
                    "key", key,
                    "occurrence", occurrence,
                    "toolName", toolName,
                    "arguments", arguments,
                    "content", JsonCodec.encodeContentList(content),
                    "isError", isError,
                    "effect", effectType,
                    "suspendMetadata", suspendMeta,
                    "usage", JsonCodec.encodeUsage(usage),
                    "details", safeDetails);
        }

        @SuppressWarnings("unchecked")
        static CassetteEntry fromMap(Map<String, Object> m) {
            String key = m.get("key") instanceof String s ? s : "";
            int occ = m.get("occurrence") instanceof Number n ? n.intValue() : 0;
            String tool = m.get("toolName") instanceof String s ? s : "";
            Map<String, Object> args =
                    m.get("arguments") instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
            List<Content> blocks = JsonCodec.decodeContentList(m.get("content"));
            ToolResult.Effect effect;
            String effectType = m.get("effect") instanceof String s ? s : null;
            if ("suspend".equals(effectType)) {
                Map<String, String> meta = new java.util.LinkedHashMap<>();
                if (m.get("suspendMetadata") instanceof Map<?, ?> raw) {
                    raw.forEach((k, v) -> {
                        if (k != null && v != null) meta.put(String.valueOf(k), String.valueOf(v));
                    });
                }
                effect = new ToolResult.Effect.Suspend(meta);
            } else if ("terminate".equals(effectType) || Boolean.TRUE.equals(m.get("terminating"))) {
                effect = new ToolResult.Effect.Terminate();
            } else {
                effect = new ToolResult.Effect.None();
            }
            return new CassetteEntry(
                    key,
                    occ,
                    tool,
                    args,
                    blocks == null ? List.of() : blocks,
                    Boolean.TRUE.equals(m.get("isError")),
                    effect,
                    JsonCodec.decodeUsage(m.get("usage")),
                    m.get("details"));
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
            Set<String> excludedTools,
            VcrEngine<CassetteEntry, ToolResult> existingReplayEngine) {
        this.cassette =
                Objects.requireNonNull(cassette, "cassette").toAbsolutePath().normalize();
        this.requestedMode = Objects.requireNonNull(requestedMode, "requestedMode");
        this.matchMode = matchMode == null ? Vcr.MatchMode.BY_REQUEST : matchMode;
        this.onlyTools = onlyTools == null ? Set.of() : Set.copyOf(onlyTools);
        this.excludedTools = excludedTools == null ? Set.of() : Set.copyOf(excludedTools);
        this.effectiveMode = requestedMode == Vcr.Mode.AUTO
                ? (CassetteIo.hasContent(this.cassette) ? Vcr.Mode.REPLAY : Vcr.Mode.RECORD)
                : requestedMode;
        this.engine = (existingReplayEngine != null && this.effectiveMode == Vcr.Mode.REPLAY)
                ? existingReplayEngine.reuseReplay(this.matchMode == Vcr.MatchMode.SEQUENTIAL)
                : new VcrEngine<>(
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
        return new RecordingTools(cassette, Vcr.Mode.RECORD, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of(), null);
    }

    public static RecordingTools replay(Path cassette) {
        return new RecordingTools(cassette, Vcr.Mode.REPLAY, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of(), null);
    }

    public static RecordingTools auto(Path cassette) {
        return new RecordingTools(cassette, Vcr.Mode.AUTO, Vcr.MatchMode.BY_REQUEST, Set.of(), Set.of(), null);
    }

    public static RecordingTools of(Path cassette, Vcr.Mode mode, Vcr.MatchMode matchMode) {
        return new RecordingTools(cassette, mode, matchMode, Set.of(), Set.of(), null);
    }

    public RecordingTools withMatchMode(Vcr.MatchMode updated) {
        return new RecordingTools(
                cassette,
                requestedMode,
                updated,
                onlyTools,
                excludedTools,
                effectiveMode == Vcr.Mode.REPLAY ? engine : null);
    }

    /** Restricts recording/replaying to the given tool names; all other tools pass through live. */
    public RecordingTools withOnlyTools(String... names) {
        return new RecordingTools(
                cassette,
                requestedMode,
                matchMode,
                names == null ? Set.of() : Set.of(names),
                excludedTools,
                effectiveMode == Vcr.Mode.REPLAY ? engine : null);
    }

    /** Excludes the given tool names from recording/replaying so they always pass through live. */
    public RecordingTools withExcludedTools(String... names) {
        return new RecordingTools(
                cassette,
                requestedMode,
                matchMode,
                onlyTools,
                names == null ? Set.of() : Set.of(names),
                effectiveMode == Vcr.Mode.REPLAY ? engine : null);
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

        String key = engine.isReplay() && engine.isSequential() ? "" : fingerprint(name, call.arguments());

        if (engine.isReplay()) {
            int occurrence = engine.nextOccurrence(key);
            return engine.resolveReplay(name, key, occurrence);
        }

        ToolResult result = next.proceed(call);
        ToolResult effective = result == null ? ToolResult.text("") : result;
        int occurrence = engine.nextOccurrence(key);
        engine.record(new CassetteEntry(
                key,
                occurrence,
                name,
                call.arguments(),
                effective.content(),
                effective.isError(),
                effective.effect(),
                effective.usage(),
                effective.details()));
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
