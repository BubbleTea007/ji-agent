package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

import io.github.bubbletea007.ji.ai.ChatOptions.ResponseFormat;
import io.github.bubbletea007.ji.ai.ChatOptions.ToolChoice;

import static io.github.bubbletea007.ji.ai.JsonCodec.obj;
import static io.github.bubbletea007.ji.ai.JsonCodec.sanitize;

/** Package-private Anthropic Messages API wire protocol. */
final class AnthropicProtocol implements HttpChatModel.Protocol {
    private static final Pattern NON_ID_CHAR = Pattern.compile("[^a-zA-Z0-9_-]");

    private final ModelInfo info;

    AnthropicProtocol(ModelInfo info) {
        this.info = info;
    }

    @Override
    public URI endpoint(String baseUrl) {
        return URI.create(baseUrl.endsWith("/v1") ? baseUrl + "/messages" : baseUrl + "/v1/messages");
    }

    @Override
    public Map<String, Object> buildBody(ChatModel.Request request) {
        Prompt ctx = request.prompt();
        ChatOptions opts = request.options();
        int maxTokens = opts.maxTokens() != null ? opts.maxTokens() : Models.ANTHROPIC_DEFAULT_MAX_TOKENS;
        String sys = ctx.effectiveSystemPrompt();
        Map<String, Object> body = obj(
                "model",
                info.id(),
                "stream",
                true,
                "max_tokens",
                maxTokens,
                "cache_control",
                Map.of("type", "ephemeral"),
                "system",
                sys.isEmpty() ? null : sanitize(sys),
                "stop_sequences",
                opts.stopSequences().isEmpty() ? null : opts.stopSequences());

        Map<String, Object> outputConfig = new LinkedHashMap<>();
        ThinkingLevel level = opts.thinkingLevel();
        if (level != null && level.isEnabled() && info.reasoning()) {
            body.put("thinking", Map.of("type", "adaptive"));
            outputConfig.put("effort", mapThinkingEffort(level));
        } else {
            if (level == ThinkingLevel.OFF && info.reasoning()) {
                body.put("thinking", Map.of("type", "disabled"));
            }
            if (opts.temperature() != null) body.put("temperature", opts.temperature());
            if (opts.topP() != null) body.put("top_p", opts.topP());
        }
        if (!ctx.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>(ctx.tools().size());
            for (ToolDefinition td : ctx.tools()) {
                tools.add(obj(
                        "name", td.name(),
                        "description", td.description(),
                        "input_schema", td.parameters().toMap()));
            }
            body.put("tools", tools);
        }
        if (opts.toolChoice() != null) {
            body.put(
                    "tool_choice",
                    switch (opts.toolChoice()) {
                        case ToolChoice.Auto ignored -> Map.of("type", "auto");
                        case ToolChoice.None ignored -> Map.of("type", "none");
                        case ToolChoice.Required ignored -> Map.of("type", "any");
                        case ToolChoice.Specific s -> Map.of("type", "tool", "name", s.name());
                    });
        }
        if (opts.responseFormat() instanceof ResponseFormat.JsonSchema js) {
            outputConfig.put(
                    "format",
                    Map.of("type", "json_schema", "schema", js.schema().toMap()));
        } else if (opts.responseFormat() instanceof ResponseFormat.JsonObject) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "Anthropic Messages API does not support untyped ResponseFormat.JsonObject; use ResponseFormat.JsonSchema instead.");
        }
        if (!outputConfig.isEmpty()) body.put("output_config", outputConfig);
        body.put("messages", mapMessages(ctx.messages(), info.provider()));
        return body;
    }

    @Override
    public void onSseEvent(AssistantStream stream, String evType, String data) {
        JsonNode ev = JsonCodec.parse(data);
        switch (ev.path("type").asString(evType == null ? "" : evType)) {
            case "message_start" -> {
                JsonNode msg = ev.path("message");
                stream.model(msg.path("model").asString(""));
                if (msg.hasNonNull("usage")) stream.usage(mergeUsage(msg.get("usage"), stream.usage()));
            }
            case "content_block_start" -> {
                int idx = ev.path("index").asInt(0);
                JsonNode b = ev.path("content_block");
                switch (b.path("type").asString("")) {
                    case "text" -> stream.text(b.path("text").asString(""));
                    case "thinking" -> {
                        stream.startThinking();
                        stream.thinking(b.path("thinking").asString(""));
                        if (b.hasNonNull("signature")) {
                            stream.appendThinkingSignature(b.get("signature").asString(""));
                        }
                    }
                    case "redacted_thinking" ->
                        stream.redactedThinking(b.path("data").asString(null));
                    case "tool_use" ->
                        stream.openTool(
                                idx,
                                b.path("id").asString("toolu_" + idx),
                                b.path("name").asString(""));
                    default -> {}
                }
            }
            case "content_block_delta" -> {
                int idx = ev.path("index").asInt(0);
                JsonNode d = ev.path("delta");
                switch (d.path("type").asString("")) {
                    case "text_delta" -> stream.text(d.path("text").asString(""));
                    case "thinking_delta" -> stream.thinking(d.path("thinking").asString(""));
                    case "signature_delta" ->
                        stream.appendThinkingSignature(d.path("signature").asString(""));
                    case "input_json_delta" ->
                        stream.toolDelta(idx, d.path("partial_json").asString(""));
                    default -> {}
                }
            }
            case "content_block_stop" -> stream.closeBlock(ev.path("index").asInt(0));
            case "message_delta" -> {
                JsonNode d = ev.path("delta");
                if (d.hasNonNull("stop_reason")) {
                    String reason = d.get("stop_reason").asString("");
                    stream.stopStatus(reason);
                    if ("refusal".equals(reason)) {
                        stream.error(d.path("stop_details").path("explanation").asString("Anthropic refused request"));
                    }
                }
                if (ev.hasNonNull("usage")) stream.usage(mergeUsage(ev.get("usage"), stream.usage()));
            }
            case "message_stop" -> stream.markDone();
            case "error" -> {
                JsonNode err = ev.path("error");
                throw ProtocolSupport.streamError(
                        err.path("type").asString(""), null, err.path("message").asString("Anthropic stream error"));
            }
            default -> {}
        }
    }

    private static List<Map<String, Object>> mapMessages(List<Message> messages, String provider) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> {
                    var blocks = mapBlocks(u.content(), false);
                    if (!blocks.isEmpty()) ProtocolSupport.appendGroupedRole(out, "user", "content", blocks);
                }
                case Message.Assistant a -> {
                    var blocks = mapBlocks(a.content(), Objects.equals(provider, a.provider()));
                    if (!blocks.isEmpty()) ProtocolSupport.appendGroupedRole(out, "assistant", "content", blocks);
                }
                case Message.ToolResult ignored -> {
                    List<Map<String, Object>> blocks = new ArrayList<>();
                    while (i < messages.size() && messages.get(i) instanceof Message.ToolResult tr) {
                        var parts = mapBlocks(tr.content(), false);
                        blocks.add(obj(
                                "type",
                                "tool_result",
                                "tool_use_id",
                                normId(tr.toolCallId()),
                                "is_error",
                                tr.isError(),
                                "content",
                                parts.isEmpty() ? null : parts));
                        i++;
                    }
                    i--;
                    ProtocolSupport.appendGroupedRole(out, "user", "content", blocks);
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> mapBlocks(List<Content> blocks, boolean includeThinking) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Content c : blocks) {
            switch (c) {
                case Content.Text t -> {
                    if (!t.text().isEmpty()) out.add(Map.of("type", "text", "text", sanitize(t.text())));
                }
                case Content.Image img -> {
                    Map<String, Object> source;
                    if (img.isUrl()) {
                        source = Map.of("type", "url", "url", img.data());
                    } else {
                        String mime = img.mimeType().isBlank() ? "image/png" : img.mimeType();
                        source = Map.of(
                                "type", "base64", "media_type", mime, "data", ProtocolSupport.toRawBase64(img.data()));
                    }
                    out.add(Map.of("type", "image", "source", source));
                }
                case Content.Document doc -> {
                    String mime = doc.mimeType().isBlank() ? "application/pdf" : doc.mimeType();
                    Map<String, Object> source = doc.isUrl()
                            ? Map.of("type", "url", "url", doc.data())
                            : Map.of(
                                    "type",
                                    "base64",
                                    "media_type",
                                    mime,
                                    "data",
                                    ProtocolSupport.toRawBase64(doc.data()));
                    out.add(obj(
                            "type",
                            "document",
                            "title",
                            doc.filename().isBlank() ? null : doc.filename(),
                            "source",
                            source));
                }
                case Content.Thinking th -> {
                    if (!includeThinking) break;
                    if (th.redacted() && th.signature() != null) {
                        out.add(Map.of("type", "redacted_thinking", "data", th.signature()));
                    } else if (th.signature() != null && !th.signature().isEmpty()) {
                        out.add(Map.of(
                                "type", "thinking", "thinking", sanitize(th.thinking()), "signature", th.signature()));
                    }
                }
                case Content.ToolCall tc ->
                    out.add(Map.of(
                            "type", "tool_use", "id", normId(tc.id()), "name", tc.name(), "input", tc.arguments()));
            }
        }
        return out;
    }

    private static String mapThinkingEffort(ThinkingLevel level) {
        return switch (level) {
            case OFF, MINIMAL, LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH -> "high";
            case XHIGH, MAX -> "max";
        };
    }

    private static String normId(String id) {
        String s = NON_ID_CHAR.matcher(id).replaceAll("_");
        return s.length() <= 64 ? s : s.substring(0, 64);
    }

    private static Usage mergeUsage(JsonNode u, Usage prev) {
        long in = u.hasNonNull("input_tokens") ? u.get("input_tokens").asLong() : prev.input();
        long out = u.hasNonNull("output_tokens") ? u.get("output_tokens").asLong() : prev.output();
        long cr = u.hasNonNull("cache_read_input_tokens")
                ? u.get("cache_read_input_tokens").asLong()
                : prev.cacheRead();
        long cw = u.hasNonNull("cache_creation_input_tokens")
                ? u.get("cache_creation_input_tokens").asLong()
                : prev.cacheWrite();
        return new Usage(in, out, cr, cw, prev.reasoning(), in + out + cr + cw);
    }
}
