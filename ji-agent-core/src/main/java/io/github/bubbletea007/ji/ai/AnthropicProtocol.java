package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.*;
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
    private final boolean cacheControl;

    AnthropicProtocol(ModelInfo info, boolean cacheControl) {
        this.info = info;
        this.cacheControl = cacheControl;
    }

    @Override
    public URI endpoint(String baseUrl) {
        return URI.create(baseUrl.endsWith("/v1") ? baseUrl + "/messages" : baseUrl + "/v1/messages");
    }

    @Override
    public Map<String, Object> buildBody(ChatModel.Request request) {
        Context ctx = request.context();
        ChatOptions opts = request.options();
        Map<String, Object> cache = cacheControl ? Map.of("type", "ephemeral") : null;
        int maxTokens = opts.maxTokens() != null ? opts.maxTokens() : Models.ANTHROPIC_DEFAULT_MAX_TOKENS;
        String sys = ctx.effectiveSystemPrompt();
        Map<String, Object> body = obj(
                "model",
                info.id(),
                "stream",
                true,
                "max_tokens",
                maxTokens,
                "system",
                sys.isEmpty() ? null : List.of(obj("type", "text", "text", sanitize(sys), "cache_control", cache)),
                "stop_sequences",
                opts.stopSequences().isEmpty() ? null : opts.stopSequences());

        Integer budget = opts.thinkingBudget() != null
                ? opts.thinkingBudget()
                : (opts.thinkingLevel() != null && opts.thinkingLevel().isEnabled() && info.reasoning()
                        ? opts.thinkingLevel().defaultBudgetTokens()
                        : null);
        if (budget != null && budget > 0) {
            body.put("max_tokens", Math.max(maxTokens, budget + 1024));
            body.put("thinking", Map.of("type", "enabled", "budget_tokens", budget));
        } else {
            if (opts.thinkingLevel() == ThinkingLevel.OFF && info.reasoning()) {
                body.put("thinking", Map.of("type", "disabled"));
            }
            if (opts.temperature() != null) body.put("temperature", opts.temperature());
            if (opts.topP() != null) body.put("top_p", opts.topP());
        }
        if (!ctx.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (int i = 0; i < ctx.tools().size(); i++) {
                ToolDefinition td = ctx.tools().get(i);
                tools.add(obj(
                        "name", td.name(),
                        "description", td.description(),
                        "input_schema", td.parameters().toMap(),
                        "cache_control", i == ctx.tools().size() - 1 ? cache : null));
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
            body.put(
                    "output_config",
                    Map.of(
                            "format",
                            Map.of("type", "json_schema", "schema", js.schema().toMap())));
        }
        body.put("messages", mapMessages(ctx.messages()));
        body.putAll(opts.extraBody());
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
                    String reason = d.get("stop_reason").asString();
                    stream.stopStatus(reason);
                    if ("refusal".equals(reason)) {
                        stream.error(d.path("stop_details").path("explanation").asString("Anthropic refused request"));
                    }
                }
                if (ev.hasNonNull("usage")) stream.usage(mergeUsage(ev.get("usage"), stream.usage()));
            }
            case "error" -> {
                JsonNode err = ev.path("error");
                String errType = err.path("type").asString("");
                String msg = err.path("message").asString("Anthropic stream error");
                boolean retryable = "overloaded_error".equals(errType) || "rate_limit_error".equals(errType);
                throw new JiException(JiException.Code.PROVIDER, msg, null, retryable, null);
            }
            default -> {}
        }
    }

    private static List<Map<String, Object>> mapMessages(List<Message> messages) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> {
                    var blocks = mapBlocks(u.content());
                    if (!blocks.isEmpty()) appendUserBlocks(out, blocks);
                }
                case Message.Assistant a -> {
                    var blocks = mapBlocks(a.content());
                    if (!blocks.isEmpty()) out.add(Map.of("role", "assistant", "content", blocks));
                }
                case Message.ToolResult ignored -> {
                    List<Map<String, Object>> blocks = new ArrayList<>();
                    while (i < messages.size() && messages.get(i) instanceof Message.ToolResult tr) {
                        var parts = mapBlocks(tr.content());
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
                    appendUserBlocks(out, blocks);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void appendUserBlocks(List<Map<String, Object>> out, List<Map<String, Object>> blocks) {
        if (!out.isEmpty() && "user".equals(out.getLast().get("role"))) {
            ((List<Map<String, Object>>) out.getLast().get("content")).addAll(blocks);
        } else {
            out.add(Map.of("role", "user", "content", new ArrayList<>(blocks)));
        }
    }

    private static List<Map<String, Object>> mapBlocks(List<Content> blocks) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Content c : blocks) {
            switch (c) {
                case Content.Text t -> {
                    if (!t.text().isEmpty()) out.add(Map.of("type", "text", "text", sanitize(t.text())));
                }
                case Content.Image img ->
                    out.add(Map.of(
                            "type",
                            "image",
                            "source",
                            Map.of("type", "base64", "media_type", img.mimeType(), "data", img.data())));
                case Content.Thinking th -> {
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
