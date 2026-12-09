package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

import io.github.bubbletea007.ji.ai.ChatOptions.ResponseFormat;
import io.github.bubbletea007.ji.ai.ChatOptions.ToolChoice;
import io.github.bubbletea007.ji.ai.Models.Dialect;

import static io.github.bubbletea007.ji.ai.JsonCodec.obj;
import static io.github.bubbletea007.ji.ai.JsonCodec.sanitize;

/** Package-private OpenAI Chat Completions and OpenAI Responses wire protocols. */
final class OpenAiProtocols {
    private static final List<String> REASONING_KEYS =
            List.of("reasoning_content", "reasoning", "reasoning_text", "thinking");

    private OpenAiProtocols() {}

    static HttpChatModel.Protocol chatCompletions(ModelInfo info, Dialect dialect) {
        return new ChatCompletionsProtocol(info, dialect);
    }

    static HttpChatModel.Protocol responses(ModelInfo info, Dialect dialect) {
        return new ResponsesProtocol(info, dialect);
    }

    private record ChatCompletionsProtocol(ModelInfo info, Dialect dialect) implements HttpChatModel.Protocol {
        @Override
        public URI endpoint(String baseUrl) {
            return URI.create(baseUrl + "/chat/completions");
        }

        @Override
        public Map<String, Object> buildBody(ChatModel.Request request) {
            Context ctx = request.context();
            ChatOptions opts = request.options();
            Map<String, Object> body = baseBody(info, dialect, ctx, opts, false);
            body.put("messages", mapChatMessages(ctx, info, dialect));
            if (dialect.supportsUsageInStreaming()) body.put("stream_options", Map.of("include_usage", true));
            if (opts.maxTokens() != null) body.put(dialect.maxTokensField(), opts.maxTokens());
            if (!opts.stopSequences().isEmpty()) body.put("stop", opts.stopSequences());
            if (request.sessionId() != null
                    && !request.sessionId().isBlank()
                    && (dialect == Dialect.STANDARD || dialect == Dialect.OPENROUTER)) {
                body.put("prompt_cache_key", request.sessionId());
            }
            applyThinking(body, dialect, opts.thinkingLevel());
            return finalizeBody(body, dialect, opts);
        }

        @Override
        public void onSseEvent(AssistantStream stream, String eventType, String data) {
            JsonNode c = JsonCodec.parse(data);
            if (c.hasNonNull("error")) {
                JsonNode err = c.path("error");
                String msg = err.path("message").asString("OpenAI stream error");
                boolean retryable = HttpChatModel.isRetryableStreamError(
                        err.path("type").asString(""), err.path("code").asString(""), msg);
                throw new JiException(JiException.Code.PROVIDER, msg, null, retryable, null);
            }
            stream.model(c.path("model").asString(""));
            if (c.hasNonNull("usage")) {
                stream.usage(parseUsage(
                        c.get("usage"),
                        "prompt_tokens",
                        "completion_tokens",
                        "prompt_tokens_details",
                        "completion_tokens_details"));
            }
            for (JsonNode ch : c.path("choices")) {
                JsonNode d = ch.path("delta");
                stream.text(d.path("content").asString(""));
                for (String k : REASONING_KEYS) {
                    String th = d.path(k).asString("");
                    if (!th.isEmpty()) {
                        stream.thinking(th);
                        stream.setThinkingSignature(k);
                        break;
                    }
                }
                for (JsonNode tc : d.path("tool_calls")) {
                    int idx = tc.path("index").asInt(0);
                    String id = tc.path("id").asString("");
                    String name = tc.path("function").path("name").asString("");
                    String args = tc.path("function").path("arguments").asString("");
                    stream.openTool(idx, id.isEmpty() ? "call_" + idx : id, name);
                    stream.toolDelta(idx, args);
                }
                if (ch.hasNonNull("finish_reason"))
                    stream.stopStatus(ch.get("finish_reason").asString());
            }
        }
    }

    private record ResponsesProtocol(ModelInfo info, Dialect dialect) implements HttpChatModel.Protocol {
        @Override
        public URI endpoint(String baseUrl) {
            return URI.create(baseUrl + "/responses");
        }

        @Override
        public Map<String, Object> buildBody(ChatModel.Request request) {
            Context ctx = request.context();
            ChatOptions opts = request.options();
            Map<String, Object> body = baseBody(info, dialect, ctx, opts, true);
            String sys = ctx.effectiveSystemPrompt();
            if (!sys.isEmpty()) body.put("instructions", sanitize(sys));
            body.put("input", mapResponsesInput(ctx));
            if (opts.maxTokens() != null) body.put("max_output_tokens", opts.maxTokens());
            if (request.sessionId() != null && !request.sessionId().isBlank()) {
                body.put("prompt_cache_key", request.sessionId());
            }
            if (opts.thinkingLevel() != null && opts.thinkingLevel().isEnabled()) {
                body.put("reasoning", Map.of("effort", opts.thinkingLevel().json()));
            }
            return finalizeBody(body, dialect, opts);
        }

        @Override
        public void onSseEvent(AssistantStream stream, String evType, String data) {
            JsonNode ev = JsonCodec.parse(data);
            switch (ev.path("type").asString(evType == null ? "" : evType)) {
                case "response.created" -> captureResp(stream, ev.path("response"));
                case "response.output_item.added" -> {
                    JsonNode item = ev.path("item");
                    if ("function_call".equals(item.path("type").asString(""))) {
                        stream.openTool(
                                ev.path("output_index").asInt(0),
                                item.path("call_id").asString("call_0"),
                                item.path("name").asString(""));
                    }
                }
                case "response.output_text.delta" ->
                    stream.text(ev.path("delta").asString(""));
                case "response.reasoning_text.delta", "response.reasoning_summary_text.delta" ->
                    stream.thinking(ev.path("delta").asString(""));
                case "response.function_call_arguments.delta" ->
                    stream.toolDelta(
                            ev.path("output_index").asInt(0), ev.path("delta").asString(""));
                case "response.function_call_arguments.done" ->
                    stream.closeTool(
                            ev.path("output_index").asInt(0),
                            ev.path("arguments").asString(null));
                case "response.output_item.done" ->
                    stream.closeTool(ev.path("output_index").asInt(0), null);
                case "response.completed" -> {
                    captureResp(stream, ev.path("response"));
                    stream.stopStatus("completed");
                }
                case "response.incomplete" -> {
                    captureResp(stream, ev.path("response"));
                    stream.stopStatus("length");
                }
                case "response.failed" -> {
                    captureResp(stream, ev.path("response"));
                    JsonNode err = ev.path("response").path("error");
                    String msg = err.path("message").asString("OpenAI response failed");
                    if (HttpChatModel.isRetryableStreamError(
                            err.path("type").asString(""), err.path("code").asString(""), msg)) {
                        throw JiException.retryable(JiException.Code.PROVIDER, msg, null, null);
                    }
                    stream.stopStatus("error");
                    stream.error(msg);
                }
                case "error" -> {
                    String msg = ev.path("message").asString("OpenAI stream error");
                    if (HttpChatModel.isRetryableStreamError(
                            ev.path("type").asString(""), ev.path("code").asString(""), msg)) {
                        throw JiException.retryable(JiException.Code.PROVIDER, msg, null, null);
                    }
                    stream.stopStatus("error");
                    stream.error(msg);
                }
                default -> {}
            }
        }

        private static void captureResp(AssistantStream stream, JsonNode r) {
            stream.model(r.path("model").asString(""));
            if (r.hasNonNull("usage")) {
                stream.usage(parseUsage(
                        r.get("usage"),
                        "input_tokens",
                        "output_tokens",
                        "input_tokens_details",
                        "output_tokens_details"));
            }
        }
    }

    private static Map<String, Object> baseBody(
            ModelInfo info, Dialect dialect, Context ctx, ChatOptions opts, boolean responses) {
        boolean suppressSampling = dialect.thinkingFormat() == Dialect.ThinkingFormat.OPENAI
                && ((opts.thinkingLevel() != null && opts.thinkingLevel().isEnabled())
                        || isSamplingRestrictedOpenAiModel(info));
        Map<String, Object> body = obj(
                "model", info.id(),
                "stream", true,
                "store", dialect.supportsStore() ? false : null,
                "temperature", suppressSampling ? null : opts.temperature(),
                "top_p", suppressSampling ? null : opts.topP());
        if (!ctx.tools().isEmpty()) {
            body.put(
                    "tools",
                    ctx.tools().stream()
                            .map(td -> {
                                var fn = toolFunction(td, dialect, responses);
                                return responses ? fn : Map.of("type", "function", "function", fn);
                            })
                            .toList());
        }
        if (opts.toolChoice() != null) {
            body.put(
                    "tool_choice",
                    switch (opts.toolChoice()) {
                        case ToolChoice.Auto ignored -> "auto";
                        case ToolChoice.None ignored -> "none";
                        case ToolChoice.Required ignored -> "required";
                        case ToolChoice.Specific s ->
                            responses
                                    ? Map.of("type", "function", "name", s.name())
                                    : Map.of("type", "function", "function", Map.of("name", s.name()));
                    });
        }
        applyResponseFormat(body, dialect, opts.responseFormat(), responses);
        return body;
    }

    private static boolean isSamplingRestrictedOpenAiModel(ModelInfo info) {
        if (!info.reasoning() || info.id() == null) return false;
        String id = info.id().toLowerCase(java.util.Locale.ROOT);
        int slash = id.lastIndexOf('/');
        if (slash >= 0) id = id.substring(slash + 1);
        return id.equals("o1")
                || id.startsWith("o1-")
                || id.equals("o3")
                || id.startsWith("o3-")
                || id.equals("o4")
                || id.startsWith("o4-");
    }

    private static Map<String, Object> finalizeBody(Map<String, Object> body, Dialect dialect, ChatOptions opts) {
        body.putAll(dialect.extraBody());
        body.putAll(opts.extraBody());
        return body;
    }

    private static Map<String, Object> toolFunction(ToolDefinition td, Dialect dialect, boolean responses) {
        boolean strict =
                dialect.supportsStrictTools() && td.strict() && td.parameters().strictCompatible();
        return obj(
                "type", responses ? "function" : null,
                "name", td.name(),
                "description", td.description(),
                "parameters", td.parameters().toMap(),
                "strict", (responses || strict) ? strict : null);
    }

    private static List<Map<String, Object>> mapChatMessages(Context ctx, ModelInfo info, Dialect dialect) {
        List<Map<String, Object>> out = new ArrayList<>();
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of(
                    "role",
                    info.reasoning() && dialect.supportsDeveloperRole() ? "developer" : "system",
                    "content",
                    sanitize(sys)));
        }
        List<Message> messages = ctx.messages();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(mapUser(u, false));
                case Message.Assistant a -> {
                    String text = a.text();
                    String reasoning = dialect.requiresReasoningContentOnAssistant()
                                    && !a.thinking().isEmpty()
                            ? sanitize(a.thinking())
                            : null;
                    if (text.isEmpty() && a.toolCalls().isEmpty() && reasoning == null) break;
                    out.add(obj(
                            "role",
                            "assistant",
                            "content",
                            text.isEmpty() ? null : sanitize(text),
                            "reasoning_content",
                            reasoning,
                            "tool_calls",
                            a.toolCalls().isEmpty()
                                    ? null
                                    : a.toolCalls().stream()
                                            .map(c -> Map.of(
                                                    "id",
                                                    c.id(),
                                                    "type",
                                                    "function",
                                                    "function",
                                                    Map.of(
                                                            "name",
                                                            c.name(),
                                                            "arguments",
                                                            JsonCodec.write(c.arguments()))))
                                            .toList()));
                }
                case Message.ToolResult ignored -> {
                    List<Content> deferredImages = new ArrayList<>();
                    while (i < messages.size() && messages.get(i) instanceof Message.ToolResult tr) {
                        boolean hasImage = tr.content().stream().anyMatch(Content.Image.class::isInstance);
                        String text = sanitize(tr.text());
                        if (hasImage) {
                            if (text.isEmpty()) text = "[Image attached from tool " + tr.toolName() + "]";
                            tr.content().stream()
                                    .filter(Content.Image.class::isInstance)
                                    .forEach(deferredImages::add);
                        }
                        out.add(obj(
                                "role",
                                "tool",
                                "tool_call_id",
                                tr.toolCallId(),
                                "content",
                                text,
                                "name",
                                dialect.requiresToolResultName()
                                                && !tr.toolName().isBlank()
                                        ? tr.toolName()
                                        : null));
                        i++;
                    }
                    i--;
                    if (!deferredImages.isEmpty()) {
                        out.add(Map.of("role", "user", "content", mapParts(deferredImages, false)));
                    }
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> mapResponsesInput(Context ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Message msg : ctx.messages()) {
            switch (msg) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(mapUser(u, true));
                case Message.Assistant a -> {
                    if (!a.text().isEmpty()) out.add(Map.of("role", "assistant", "content", sanitize(a.text())));
                    for (var tc : a.toolCalls()) {
                        out.add(Map.of(
                                "type", "function_call",
                                "call_id", tc.id(),
                                "name", tc.name(),
                                "arguments", JsonCodec.write(tc.arguments())));
                    }
                }
                case Message.ToolResult tr -> {
                    boolean textOnly = tr.content().stream().allMatch(Content.Text.class::isInstance);
                    Object output = textOnly ? sanitize(tr.text()) : mapParts(tr.content(), true);
                    out.add(Map.of("type", "function_call_output", "call_id", tr.toolCallId(), "output", output));
                }
            }
        }
        return out;
    }

    private static Map<String, Object> mapUser(Message.User u, boolean responses) {
        if (u.content().stream().allMatch(Content.Text.class::isInstance)) {
            return Map.of("role", "user", "content", sanitize(u.text()));
        }
        return Map.of("role", "user", "content", mapParts(u.content(), responses));
    }

    private static List<Map<String, Object>> mapParts(List<Content> content, boolean responses) {
        List<Map<String, Object>> parts = new ArrayList<>(content.size());
        for (Content c : content) {
            if (c instanceof Content.Text t) {
                parts.add(Map.of("type", responses ? "input_text" : "text", "text", sanitize(t.text())));
            } else if (c instanceof Content.Image img) {
                String url = "data:" + img.mimeType() + ";base64," + img.data();
                parts.add(
                        responses
                                ? Map.of("type", "input_image", "detail", "auto", "image_url", url)
                                : Map.of("type", "image_url", "image_url", Map.of("url", url)));
            }
        }
        return parts;
    }

    private static void applyThinking(Map<String, Object> body, Dialect dialect, ThinkingLevel level) {
        if (level == null) return;
        switch (dialect.thinkingFormat()) {
            case DEEPSEEK -> body.put("thinking", Map.of("type", level.isEnabled() ? "enabled" : "disabled"));
            case OPENROUTER ->
                body.put("reasoning", level.isEnabled() ? Map.of("effort", level.json()) : Map.of("enabled", false));
            case OPENAI -> {
                if (level.isEnabled()) body.put("reasoning_effort", level.json());
            }
            case NONE -> {}
        }
    }

    private static void applyResponseFormat(
            Map<String, Object> body, Dialect dialect, ResponseFormat fmt, boolean responses) {
        if (fmt == null
                || fmt instanceof ResponseFormat.Text
                || dialect.structuredOutputMode() == Dialect.StructuredOutputMode.NONE) return;
        Map<String, Object> spec;
        if (fmt instanceof ResponseFormat.JsonObject
                || dialect.structuredOutputMode() == Dialect.StructuredOutputMode.JSON_OBJECT) {
            spec = Map.of("type", "json_object");
        } else {
            ResponseFormat.JsonSchema js = (ResponseFormat.JsonSchema) fmt;
            boolean strict = js.strict() && js.schema().strictCompatible();
            var inner = obj(
                    "type",
                    responses ? "json_schema" : null,
                    "name",
                    js.name(),
                    "description",
                    js.description() == null || js.description().isBlank() ? null : js.description(),
                    "schema",
                    js.schema().toMap(),
                    "strict",
                    strict);
            spec = responses ? inner : Map.of("type", "json_schema", "json_schema", inner);
        }
        body.put(responses ? "text" : "response_format", responses ? Map.of("format", spec) : spec);
    }

    private static Usage parseUsage(JsonNode u, String inK, String outK, String inD, String outD) {
        long in = u.path(inK).asLong(0);
        long out = u.path(outK).asLong(0);
        long cached = u.path(inD).path("cached_tokens").asLong(0);
        long reas = u.path(outD).path("reasoning_tokens").asLong(0);
        return new Usage(
                Math.max(0, in - cached),
                out,
                cached,
                0,
                reas,
                u.path("total_tokens").asLong(in + out));
    }
}
