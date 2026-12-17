package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

import io.github.bubbletea007.ji.ai.ChatOptions.ResponseFormat;
import io.github.bubbletea007.ji.ai.ChatOptions.ToolChoice;

import static io.github.bubbletea007.ji.ai.JsonCodec.obj;
import static io.github.bubbletea007.ji.ai.JsonCodec.sanitize;

/** Package-private OpenAI Chat Completions and OpenAI Responses wire protocols. */
final class OpenAiProtocols {
    private static final List<String> REASONING_KEYS =
            List.of("reasoning_content", "reasoning", "reasoning_text", "thinking");

    private OpenAiProtocols() {}

    static HttpChatModel.Protocol chatCompletions(ModelInfo info) {
        return new ChatCompletionsProtocol(info);
    }

    static HttpChatModel.Protocol responses(ModelInfo info) {
        return new ResponsesProtocol(info);
    }

    private record ChatCompletionsProtocol(ModelInfo info) implements HttpChatModel.Protocol {
        @Override
        public URI endpoint(String baseUrl) {
            return URI.create(baseUrl + "/chat/completions");
        }

        @Override
        public Map<String, Object> buildBody(ChatModel.Request request) {
            Prompt ctx = request.prompt();
            ChatOptions opts = request.options();
            Map<String, Object> body = baseBody(info, ctx, opts, false);
            body.put("messages", mapChatMessages(ctx));
            body.put("stream_options", Map.of("include_usage", true));
            if (opts.maxTokens() != null) body.put("max_tokens", opts.maxTokens());
            if (!opts.stopSequences().isEmpty()) body.put("stop", opts.stopSequences());
            return body;
        }

        @Override
        public void onSseEvent(AssistantStream stream, String eventType, String data) {
            JsonNode c = JsonCodec.parse(data);
            if (c.hasNonNull("error")) {
                JsonNode err = c.path("error");
                throw HttpChatModel.streamError(
                        err.path("type").asString(""),
                        err.path("code").asString(""),
                        err.path("message").asString("OpenAI stream error"));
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
                    stream.closeCompletedToolsBefore(idx);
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

    private record ResponsesProtocol(ModelInfo info) implements HttpChatModel.Protocol {
        @Override
        public URI endpoint(String baseUrl) {
            return URI.create(baseUrl + "/responses");
        }

        @Override
        public Map<String, Object> buildBody(ChatModel.Request request) {
            Prompt ctx = request.prompt();
            ChatOptions opts = request.options();
            Map<String, Object> body = baseBody(info, ctx, opts, true);
            body.put("input", mapResponsesInput(ctx));
            if (opts.maxTokens() != null) body.put("max_output_tokens", opts.maxTokens());
            if (request.sessionId() != null && !request.sessionId().isBlank()) {
                body.put("prompt_cache_key", request.sessionId());
            }
            if (opts.thinkingLevel() != null) {
                String effort = opts.thinkingLevel() == ThinkingLevel.OFF
                        ? "none"
                        : opts.thinkingLevel().json();
                body.put("reasoning", Map.of("effort", effort));
            }
            return body;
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
                    throw HttpChatModel.streamError(
                            err.path("type").asString(""),
                            err.path("code").asString(""),
                            err.path("message").asString("OpenAI response failed"));
                }
                case "error" -> {
                    JsonNode err = ev.has("error") && ev.get("error").isObject() ? ev.get("error") : ev;
                    throw HttpChatModel.streamError(
                            err.path("type").asString(""),
                            err.path("code").asString(""),
                            err.path("message").asString("OpenAI stream error"));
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

    private static Map<String, Object> baseBody(ModelInfo info, Prompt ctx, ChatOptions opts, boolean responses) {
        boolean suppressSampling = responses
                && opts.thinkingLevel() != null
                && opts.thinkingLevel().isEnabled();
        Map<String, Object> body = obj(
                "model", info.id(),
                "stream", true,
                "store", responses ? false : null,
                "temperature", suppressSampling ? null : opts.temperature(),
                "top_p", suppressSampling ? null : opts.topP());
        if (!ctx.tools().isEmpty()) {
            body.put(
                    "tools",
                    ctx.tools().stream()
                            .map(td -> {
                                var fn = toolFunction(td, responses);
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
        applyResponseFormat(body, opts.responseFormat(), responses);
        return body;
    }

    private static Map<String, Object> toolFunction(ToolDefinition td, boolean responses) {
        boolean strict = td.strict() && td.parameters().strictCompatible();
        return obj(
                "type", responses ? "function" : null,
                "name", td.name(),
                "description", td.description(),
                "parameters", td.parameters().toMap(),
                "strict", strict ? Boolean.TRUE : (responses ? Boolean.FALSE : null));
    }

    private static List<Map<String, Object>> mapChatMessages(Prompt ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of("role", "system", "content", sanitize(sys)));
        }
        List<Message> messages = ctx.messages();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(mapUser(u, false));
                case Message.Assistant a -> {
                    String text = a.text();
                    String reasoning = extractReasoningContent(a);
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
                    List<Content> deferredMedia = new ArrayList<>();
                    while (i < messages.size() && messages.get(i) instanceof Message.ToolResult tr) {
                        boolean hasMedia = tr.content().stream()
                                .anyMatch(b -> b instanceof Content.Image || b instanceof Content.Document);
                        String text = sanitize(tr.text());
                        if (hasMedia) {
                            if (text.isEmpty()) text = "[Attachment from tool " + tr.toolName() + "]";
                            tr.content().stream()
                                    .filter(b -> b instanceof Content.Image || b instanceof Content.Document)
                                    .forEach(deferredMedia::add);
                        }
                        out.add(Map.of("role", "tool", "tool_call_id", tr.toolCallId(), "content", text));
                        i++;
                    }
                    i--;
                    if (!deferredMedia.isEmpty()) {
                        out.add(Map.of("role", "user", "content", mapParts(deferredMedia, false)));
                    }
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> mapResponsesInput(Prompt ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        // Place system instructions as leading developer message for prefix KV-Cache hits (GPT-6.2+ standard).
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of("role", "developer", "content", sanitize(sys)));
        }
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
                String url =
                        img.isUrl() ? img.data() : HttpChatModel.toDataUri(img.data(), img.mimeType(), "image/png");
                parts.add(
                        responses
                                ? Map.of("type", "input_image", "detail", "auto", "image_url", url)
                                : Map.of("type", "image_url", "image_url", Map.of("url", url)));
            } else if (c instanceof Content.Document doc) {
                String filename = defaultFilename(doc);
                if (responses) {
                    if (doc.isUrl()) {
                        parts.add(Map.of("type", "input_file", "file_url", doc.data()));
                    } else {
                        String dataUri = HttpChatModel.toDataUri(doc.data(), doc.mimeType(), "application/pdf");
                        parts.add(Map.of("type", "input_file", "filename", filename, "file_data", dataUri));
                    }
                } else {
                    if (doc.isUrl()) {
                        parts.add(Map.of(
                                "type",
                                "file",
                                "file",
                                obj(
                                        "file_url",
                                        doc.data(),
                                        "filename",
                                        doc.filename().isBlank() ? null : doc.filename())));
                    } else {
                        String dataUri = HttpChatModel.toDataUri(doc.data(), doc.mimeType(), "application/pdf");
                        parts.add(Map.of("type", "file", "file", Map.of("filename", filename, "file_data", dataUri)));
                    }
                }
            }
        }
        return parts;
    }

    private static String defaultFilename(Content.Document doc) {
        if (!doc.filename().isBlank()) return doc.filename();
        return "application/pdf".equalsIgnoreCase(doc.mimeType()) ? "document.pdf" : "document";
    }

    /**
     * Automatically replays {@code reasoning_content} on Chat Completions assistant turns only when
     * the server itself originally streamed that exact field (preventing cross-provider leakage).
     */
    private static String extractReasoningContent(Message.Assistant a) {
        StringBuilder sb = null;
        for (Content c : a.content()) {
            if (c instanceof Content.Thinking th
                    && "reasoning_content".equals(th.signature())
                    && !th.thinking().isEmpty()) {
                if (sb == null) sb = new StringBuilder();
                sb.append(sanitize(th.thinking()));
            }
        }
        return sb == null ? null : sb.toString();
    }

    private static void applyResponseFormat(Map<String, Object> body, ResponseFormat fmt, boolean responses) {
        if (fmt == null || fmt instanceof ResponseFormat.Text) return;
        Map<String, Object> spec;
        if (fmt instanceof ResponseFormat.JsonObject) {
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
