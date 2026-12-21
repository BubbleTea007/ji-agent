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

/** Package-private OpenAI Responses API ({@code /responses}) wire protocol. */
final class OpenAiResponsesProtocol implements HttpChatModel.Protocol {
    private final ModelInfo info;

    OpenAiResponsesProtocol(ModelInfo info) {
        this.info = info;
    }

    @Override
    public URI endpoint(String baseUrl) {
        return URI.create(baseUrl + "/responses");
    }

    @Override
    public Map<String, Object> buildBody(ChatModel.Request request) {
        Prompt ctx = request.prompt();
        ChatOptions opts = request.options();
        boolean suppressSampling =
                opts.thinkingLevel() != null && opts.thinkingLevel().isEnabled();
        Map<String, Object> body = obj(
                "model",
                info.id(),
                "stream",
                true,
                "store",
                false,
                "temperature",
                suppressSampling ? null : opts.temperature(),
                "top_p",
                suppressSampling ? null : opts.topP(),
                "max_output_tokens",
                opts.maxTokens(),
                "prompt_cache_key",
                request.sessionId() != null && !request.sessionId().isBlank() ? request.sessionId() : null);

        if (opts.thinkingLevel() != null) {
            body.put("reasoning", Map.of("effort", mapThinkingEffort(opts.thinkingLevel())));
        }
        if (!ctx.tools().isEmpty()) {
            body.put(
                    "tools",
                    ctx.tools().stream()
                            .map(OpenAiResponsesProtocol::toolFunction)
                            .toList());
        }
        if (opts.toolChoice() != null) {
            body.put(
                    "tool_choice",
                    switch (opts.toolChoice()) {
                        case ToolChoice.Auto ignored -> "auto";
                        case ToolChoice.None ignored -> "none";
                        case ToolChoice.Required ignored -> "required";
                        case ToolChoice.Specific s -> Map.of("type", "function", "name", s.name());
                    });
        }
        applyResponseFormat(body, opts.responseFormat());
        body.put("input", mapInput(ctx));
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
            case "response.output_text.delta" -> stream.text(ev.path("delta").asString(""));
            case "response.refusal.delta" -> stream.refusal(ev.path("delta").asString(""));
            case "response.reasoning_text.delta", "response.reasoning_summary_text.delta" ->
                stream.thinking(ev.path("delta").asString(""));
            case "response.function_call_arguments.delta" ->
                stream.toolDelta(
                        ev.path("output_index").asInt(0), ev.path("delta").asString(""));
            case "response.function_call_arguments.done" ->
                stream.closeTool(
                        ev.path("output_index").asInt(0), ev.path("arguments").asString(null));
            case "response.output_item.done" ->
                stream.closeTool(ev.path("output_index").asInt(0), null);
            case "response.completed" -> {
                captureResp(stream, ev.path("response"));
                stream.stopStatus("completed");
            }
            case "response.incomplete" -> {
                JsonNode r = ev.path("response");
                captureResp(stream, r);
                String reason = r.path("incomplete_details").path("reason").asString("");
                if ("content_filter".equals(reason)) {
                    stream.stopStatus("content_filter");
                    stream.error("OpenAI incomplete: content_filter");
                } else {
                    stream.stopStatus("length");
                }
            }
            case "response.failed" -> {
                captureResp(stream, ev.path("response"));
                JsonNode err = ev.path("response").path("error");
                throw ProtocolSupport.streamError(
                        err.path("type").asString(""),
                        err.path("code").asString(""),
                        err.path("message").asString("OpenAI response failed"));
            }
            case "error" -> {
                JsonNode err = ev.has("error") && ev.get("error").isObject() ? ev.get("error") : ev;
                throw ProtocolSupport.streamError(
                        err.path("type").asString(""),
                        err.path("code").asString(""),
                        err.path("message").asString("OpenAI stream error"));
            }
            default -> {}
        }
    }

    private static String mapThinkingEffort(ThinkingLevel level) {
        return switch (level) {
            case OFF -> "none";
            case MINIMAL -> "minimal";
            case LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH -> "high";
            case XHIGH, MAX -> "xhigh";
        };
    }

    private static void captureResp(AssistantStream stream, JsonNode r) {
        stream.model(r.path("model").asString(""));
        if (r.hasNonNull("usage")) {
            stream.usage(ProtocolSupport.parseOpenAiUsage(
                    r.get("usage"), "input_tokens", "output_tokens", "input_tokens_details", "output_tokens_details"));
        }
    }

    private static Map<String, Object> toolFunction(ToolDefinition td) {
        boolean strict = td.strict() && td.parameters().strictCompatible();
        return obj(
                "type", "function",
                "name", td.name(),
                "description", td.description(),
                "parameters", td.parameters().toMap(),
                "strict", strict);
    }

    private static void applyResponseFormat(Map<String, Object> body, ResponseFormat fmt) {
        if (fmt == null || fmt instanceof ResponseFormat.Text) return;
        Map<String, Object> spec;
        if (fmt instanceof ResponseFormat.JsonObject) {
            spec = Map.of("type", "json_object");
        } else {
            ResponseFormat.JsonSchema js = (ResponseFormat.JsonSchema) fmt;
            boolean strict = js.strict() && js.schema().strictCompatible();
            spec = obj(
                    "type",
                    "json_schema",
                    "name",
                    js.name(),
                    "description",
                    js.description() == null || js.description().isBlank() ? null : js.description(),
                    "schema",
                    js.schema().toMap(),
                    "strict",
                    strict);
        }
        body.put("text", Map.of("format", spec));
    }

    private static List<Map<String, Object>> mapInput(Prompt ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        // Leading developer message preserves prefix KV-cache locality.
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of("role", "developer", "content", sanitize(sys)));
        }
        for (Message msg : ctx.messages()) {
            switch (msg) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(mapUser(u));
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
                    Object output = textOnly ? sanitize(tr.text()) : mapParts(tr.content());
                    out.add(Map.of("type", "function_call_output", "call_id", tr.toolCallId(), "output", output));
                }
            }
        }
        return out;
    }

    private static Map<String, Object> mapUser(Message.User u) {
        if (u.content().stream().allMatch(Content.Text.class::isInstance)) {
            return Map.of("role", "user", "content", sanitize(u.text()));
        }
        return Map.of("role", "user", "content", mapParts(u.content()));
    }

    private static List<Map<String, Object>> mapParts(List<Content> content) {
        List<Map<String, Object>> parts = new ArrayList<>(content.size());
        for (Content c : content) {
            if (c instanceof Content.Text t) {
                parts.add(Map.of("type", "input_text", "text", sanitize(t.text())));
            } else if (c instanceof Content.Image img) {
                String url =
                        img.isUrl() ? img.data() : ProtocolSupport.toDataUri(img.data(), img.mimeType(), "image/png");
                parts.add(Map.of("type", "input_image", "detail", "auto", "image_url", url));
            } else if (c instanceof Content.Document doc) {
                if (doc.isUrl()) {
                    parts.add(Map.of("type", "input_file", "file_url", doc.data()));
                } else {
                    String dataUri = ProtocolSupport.toDataUri(doc.data(), doc.mimeType(), "application/pdf");
                    parts.add(Map.of(
                            "type",
                            "input_file",
                            "filename",
                            ProtocolSupport.defaultFilename(doc),
                            "file_data",
                            dataUri));
                }
            }
        }
        return parts;
    }
}
