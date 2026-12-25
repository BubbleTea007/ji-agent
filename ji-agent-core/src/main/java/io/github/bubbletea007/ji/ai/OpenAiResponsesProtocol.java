package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
        boolean includeEncryptedReasoning =
                (opts.thinkingLevel() != null && opts.thinkingLevel().isEnabled())
                        || (info.reasoning() && opts.thinkingLevel() != ThinkingLevel.OFF);
        if (includeEncryptedReasoning) {
            body.put("include", List.of("reasoning.encrypted_content"));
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
        body.put("input", mapInput(ctx, info.provider()));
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
            case "response.output_item.done" -> {
                int outputIndex = ev.path("output_index").asInt(0);
                JsonNode item = ev.path("item");
                if ("reasoning".equals(item.path("type").asString(""))) {
                    String encrypted = item.path("encrypted_content").asString("");
                    List<Map<String, Object>> contentList = extractReasoningParts(item.path("content"));
                    List<Map<String, Object>> summaryList = extractReasoningParts(item.path("summary"));
                    if (!encrypted.isBlank() || !contentList.isEmpty()) {
                        String id = item.path("id").asString("");
                        String sig = JsonCodec.write(obj(
                                "type",
                                "reasoning",
                                "id",
                                id.isBlank() ? null : id,
                                "summary",
                                summaryList,
                                "content",
                                contentList.isEmpty() ? null : contentList,
                                "encrypted_content",
                                encrypted.isBlank() ? null : encrypted));
                        if (stream.setThinkingSignature(sig)) {
                            stream.closeBlock(outputIndex);
                        } else if (!contentList.isEmpty()) {
                            String joined = joinReasoningText(contentList);
                            if (!joined.isEmpty()) {
                                stream.thinking(joined);
                                stream.setThinkingSignature(sig);
                                stream.closeBlock(outputIndex);
                            } else {
                                stream.redactedThinking(sig);
                            }
                        } else {
                            stream.redactedThinking(sig);
                        }
                    } else {
                        stream.closeBlock(outputIndex);
                    }
                } else {
                    stream.closeTool(outputIndex, null);
                }
            }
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
        Map<String, Object> spec = fmt instanceof ResponseFormat.JsonObject
                ? Map.of("type", "json_object")
                : ProtocolSupport.openAiJsonSchemaSpec((ResponseFormat.JsonSchema) fmt, true);
        body.put("text", Map.of("format", spec));
    }

    private static List<Map<String, Object>> mapInput(Prompt ctx, String provider) {
        List<Map<String, Object>> out = new ArrayList<>();
        // Leading developer message preserves prefix KV-cache locality.
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of("role", "developer", "content", sanitize(sys)));
        }
        for (Message msg : ctx.messages()) {
            switch (msg) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(ProtocolSupport.mapOpenAiUser(u, OpenAiResponsesProtocol::mapParts));
                case Message.Assistant a -> {
                    boolean includeReasoning = Objects.equals(provider, a.provider());
                    StringBuilder pendingText = new StringBuilder();
                    for (Content block : a.content()) {
                        switch (block) {
                            case Content.Text t -> pendingText.append(t.text());
                            case Content.Thinking th -> {
                                if (!includeReasoning
                                        || th.signature() == null
                                        || !th.signature().startsWith("{")) {
                                    break;
                                }
                                Map<String, Object> reasoningItem = decodeReasoningItem(th.signature());
                                if (reasoningItem != null) {
                                    flushAssistantText(out, pendingText);
                                    out.add(reasoningItem);
                                }
                            }
                            case Content.ToolCall tc -> {
                                flushAssistantText(out, pendingText);
                                out.add(Map.of(
                                        "type", "function_call",
                                        "call_id", tc.id(),
                                        "name", tc.name(),
                                        "arguments", JsonCodec.write(tc.arguments())));
                            }
                            default -> {}
                        }
                    }
                    flushAssistantText(out, pendingText);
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

    private static void flushAssistantText(List<Map<String, Object>> out, StringBuilder pendingText) {
        if (!pendingText.isEmpty()) {
            out.add(Map.of("role", "assistant", "content", sanitize(pendingText.toString())));
            pendingText.setLength(0);
        }
    }

    private static List<Map<String, Object>> extractReasoningParts(JsonNode arrayNode) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (arrayNode != null && arrayNode.isArray()) {
            for (JsonNode entry : arrayNode) {
                if (!entry.isObject()) continue;
                String type = entry.path("type").asString("");
                String text = entry.hasNonNull("text") ? entry.get("text").asString("") : null;
                out.add(obj("type", type.isBlank() ? null : type, "text", text));
            }
        }
        return out;
    }

    private static String joinReasoningText(List<Map<String, Object>> parts) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> part : parts) {
            if (part.get("text") instanceof String text && !text.isBlank()) {
                sb.append(text);
            }
        }
        return sb.toString();
    }

    private static Map<String, Object> decodeReasoningItem(String signature) {
        Map<String, Object> parsed = JsonCodec.tryParseObject(signature);
        if (parsed == null || !"reasoning".equals(parsed.get("type"))) return null;
        String enc = parsed.get("encrypted_content") instanceof String s && !s.isBlank() ? s : null;
        List<?> content = parsed.get("content") instanceof List<?> list && !list.isEmpty() ? list : null;
        if (enc == null && content == null) return null;
        String id = parsed.get("id") instanceof String s && !s.isBlank() ? s : null;
        List<?> summary = parsed.get("summary") instanceof List<?> list ? list : List.of();
        return obj(
                "type", "reasoning",
                "id", id,
                "summary", summary,
                "content", content,
                "encrypted_content", enc);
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
