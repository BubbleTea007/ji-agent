package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ToolDefinition;

/**
 * VCR-style JSONL record/replay {@link ChatModel} wrapper enabling zero-cost, millisecond-fast,
 * deterministic CI replay of live LLM interactions.
 */
public final class RecordingChatModel implements ChatModel {

    record CassetteEntry(String key, int occurrence, String provider, String model, Message.Assistant reply) {
        Map<String, Object> toMap() {
            return JsonCodec.obj(
                    "key", key,
                    "occurrence", occurrence,
                    "provider", provider,
                    "model", model,
                    "reply", JsonCodec.encodeMessage(reply));
        }

        static CassetteEntry fromMap(Map<String, Object> m) {
            String key = m.get("key") instanceof String s ? s : "";
            int occ = m.get("occurrence") instanceof Number n ? n.intValue() : 0;
            String prov = m.get("provider") instanceof String s ? s : null;
            String mod = m.get("model") instanceof String s ? s : null;
            Message decoded = m.get("reply") == null ? null : JsonCodec.decodeMessage(m.get("reply"));
            Message.Assistant reply = decoded instanceof Message.Assistant a ? a : Message.assistant("");
            return new CassetteEntry(key, occ, prov, mod, reply);
        }
    }

    private static final ModelInfo DEFAULT_REPLAY_INFO = new ModelInfo("replay", "cassette", 128_000, true);

    private final ChatModel delegate;
    private final Path cassette;
    private final Vcr.Mode requestedMode;
    private final Vcr.Mode effectiveMode;
    private final Vcr.MatchMode matchMode;
    private final ModelInfo info;
    private final VcrEngine<CassetteEntry, Message.Assistant> engine;

    private RecordingChatModel(
            ChatModel delegate,
            Path cassette,
            Vcr.Mode requestedMode,
            Vcr.MatchMode matchMode,
            VcrEngine<CassetteEntry, Message.Assistant> existingEngine) {
        this.cassette =
                Objects.requireNonNull(cassette, "cassette").toAbsolutePath().normalize();
        this.requestedMode = Objects.requireNonNull(requestedMode, "requestedMode");
        this.matchMode = matchMode == null ? Vcr.MatchMode.BY_REQUEST : matchMode;
        this.effectiveMode = requestedMode == Vcr.Mode.AUTO
                ? (CassetteIo.hasContent(this.cassette) ? Vcr.Mode.REPLAY : Vcr.Mode.RECORD)
                : requestedMode;
        if (this.effectiveMode == Vcr.Mode.RECORD && delegate == null) {
            throw new IllegalArgumentException(
                    "Delegate ChatModel is required for RECORD/AUTO mode when cassette is absent");
        }
        this.delegate = delegate;
        boolean wantReplay = this.effectiveMode == Vcr.Mode.REPLAY;
        boolean seq = this.matchMode == Vcr.MatchMode.SEQUENTIAL;
        this.engine = (existingEngine != null && existingEngine.isReplay() == wantReplay)
                ? (wantReplay ? existingEngine.reuseReplay(seq) : existingEngine.reuseRecord(seq))
                : new VcrEngine<>(
                        this.cassette,
                        wantReplay,
                        seq,
                        CassetteEntry::fromMap,
                        CassetteEntry::toMap,
                        CassetteEntry::key,
                        CassetteEntry::occurrence,
                        CassetteEntry::reply);
        this.info = delegate != null ? delegate.info() : inferModelInfo(engine.replayEntries());
    }

    public static RecordingChatModel record(ChatModel delegate, Path cassette) {
        return new RecordingChatModel(
                Objects.requireNonNull(delegate, "delegate"),
                cassette,
                Vcr.Mode.RECORD,
                Vcr.MatchMode.BY_REQUEST,
                null);
    }

    public static RecordingChatModel replay(Path cassette) {
        return new RecordingChatModel(null, cassette, Vcr.Mode.REPLAY, Vcr.MatchMode.BY_REQUEST, null);
    }

    public static RecordingChatModel auto(ChatModel delegate, Path cassette) {
        return new RecordingChatModel(delegate, cassette, Vcr.Mode.AUTO, Vcr.MatchMode.BY_REQUEST, null);
    }

    public static RecordingChatModel of(ChatModel delegate, Path cassette, Vcr.Mode mode, Vcr.MatchMode matchMode) {
        return new RecordingChatModel(delegate, cassette, mode, matchMode, null);
    }

    public RecordingChatModel withMatchMode(Vcr.MatchMode updated) {
        return new RecordingChatModel(delegate, cassette, requestedMode, updated, engine);
    }

    public Vcr.Mode effectiveMode() {
        return effectiveMode;
    }

    public Path cassette() {
        return cassette;
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    @Override
    public Message.Assistant chat(Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        if (cancellation != null) cancellation.throwIfCancelled();

        String key = engine.isReplay() && engine.isSequential() ? "" : fingerprint(request);

        if (engine.isReplay()) {
            int occurrence = engine.nextOccurrence(key);
            Message.Assistant replayed = engine.resolveReplay(null, key, occurrence);
            MockChatModel.emitReply(replayed, onEvent);
            return replayed;
        }

        Message.Assistant reply = delegate.chat(request, cancellation, onEvent);
        int occurrence = engine.nextOccurrence(key);
        ModelInfo m = request.model() != null ? request.model() : info;
        engine.record(new CassetteEntry(key, occurrence, m.provider(), m.id(), reply));
        return reply;
    }

    private static ModelInfo inferModelInfo(List<CassetteEntry> entries) {
        for (CassetteEntry e : entries) {
            if (e.provider() != null
                    && !e.provider().isBlank()
                    && e.model() != null
                    && !e.model().isBlank()) {
                return ModelInfo.of(e.provider(), e.model());
            }
            Message.Assistant r = e.reply();
            if (r != null && !r.provider().isBlank() && !r.model().isBlank()) {
                return ModelInfo.of(r.provider(), r.model());
            }
        }
        return DEFAULT_REPLAY_INFO;
    }

    static String fingerprint(Request request) {
        ChatOptions opts = request.options();
        ModelInfo model = request.model();
        return CassetteIo.fingerprint(JsonCodec.obj(
                "provider", model != null ? model.provider() : null,
                "model", model != null ? model.id() : null,
                "systemPrompt", request.prompt().effectiveSystemPrompt(),
                "messages", request.prompt().messages(),
                "tools",
                        request.prompt().tools().stream()
                                .map(RecordingChatModel::fingerprintTool)
                                .toList(),
                "thinkingLevel", opts.thinkingLevel(),
                "temperature", opts.temperature(),
                "topP", opts.topP(),
                "maxTokens", opts.maxTokens(),
                "stopSequences", opts.stopSequences().isEmpty() ? null : opts.stopSequences(),
                "toolChoice", fingerprintToolChoice(opts.toolChoice()),
                "extraBody", opts.extraBody().isEmpty() ? null : opts.extraBody(),
                "responseFormat", fingerprintResponseFormat(opts.responseFormat())));
    }

    private static Object fingerprintTool(ToolDefinition td) {
        return JsonCodec.obj(
                "name", td.name(),
                "description", td.description(),
                "strict", td.strict(),
                "parameters", td.parameters().toMap());
    }

    private static Object fingerprintToolChoice(ChatOptions.ToolChoice tc) {
        if (tc == null) return null;
        return switch (tc) {
            case ChatOptions.ToolChoice.Auto ignored -> "auto";
            case ChatOptions.ToolChoice.None ignored -> "none";
            case ChatOptions.ToolChoice.Required ignored -> "required";
            case ChatOptions.ToolChoice.Specific s -> JsonCodec.obj("type", "specific", "name", s.name());
        };
    }

    private static Object fingerprintResponseFormat(ChatOptions.ResponseFormat rf) {
        if (rf == null) return null;
        return switch (rf) {
            case ChatOptions.ResponseFormat.Text ignored -> "text";
            case ChatOptions.ResponseFormat.JsonObject ignored -> "json_object";
            case ChatOptions.ResponseFormat.JsonSchema js ->
                JsonCodec.obj(
                        "type", "json_schema",
                        "name", js.name(),
                        "description", js.description(),
                        "strict", js.strict(),
                        "schema", js.schema().toMap());
        };
    }
}
