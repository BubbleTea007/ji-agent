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

/** Package-private OpenAI Chat Completions ({@code /chat/completions}) wire protocol. */
final class OpenAiChatProtocol implements HttpChatModel.Protocol {
    private static final List<String> REASONING_KEYS =
            List.of("reasoning_content", "reasoning", "reasoning_text", "thinking");

    private final ModelInfo info;

    OpenAiChatProtocol(ModelInfo info) {
        this.info = info;
    }

    @Override
    public URI endpoint(String baseUrl) {
        return URI.create(baseUrl + "/chat/completions");
    }

    @Override
    public Map<String, Object> buildBody(ChatModel.Request request) {
        Prompt ctx = request.prompt();
        ChatOptions opts = request.options();
        Map<String, Object> body = obj(
                "model", info.id(),
                "stream", true,
                "temperature", opts.temperature(),
                "top_p", opts.topP(),
                "max_tokens", opts.maxTokens(),
                "stop", opts.stopSequences().isEmpty() ? null : opts.stopSequences(),
                "stream_options", Map.of("include_usage", true));
        if (!ctx.tools().isEmpty()) {
            body.put(
                    "tools",
                    ctx.tools().stream()
                            .map(td -> Map.of("type", "function", "function", toolFunction(td)))
                            .toList());
        }
        if (opts.toolChoice() != null) {
            body.put(
                    "tool_choice",
                    switch (opts.toolChoice()) {
                        case ToolChoice.Auto ignored -> "auto";
                        case ToolChoice.None ignored -> "none";
                        case ToolChoice.Required ignored -> "required";
                        case ToolChoice.Specific s -> Map.of("type", "function", "function", Map.of("name", s.name()));
                    });
        }
        applyResponseFormat(body, opts.responseFormat());
        body.put("messages", mapMessages(ctx, info.provider()));
        return body;
    }

    @Override
    public void onSseEvent(AssistantStream stream, String eventType, String data) {
        JsonNode c = JsonCodec.parse(data);
        if (c.hasNonNull("error")) {
            JsonNode err = c.path("error");
            throw ProtocolSupport.streamError(
                    err.path("type").asString(""),
                    err.path("code").asString(""),
                    err.path("message").asString("OpenAI stream error"));
        }
        stream.model(c.path("model").asString(""));
        if (c.hasNonNull("usage")) {
            stream.usage(ProtocolSupport.parseOpenAiUsage(
                    c.get("usage"),
                    "prompt_tokens",
                    "completion_tokens",
                    "prompt_tokens_details",
                    "completion_tokens_details"));
        }
        for (JsonNode ch : c.path("choices")) {
            JsonNode d = ch.path("delta");
            stream.text(d.path("content").asString(""));
            String refusal = d.path("refusal").asString("");
            if (!refusal.isEmpty()) stream.refusal(refusal);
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
            if (ch.hasNonNull("finish_reason")) {
                stream.stopStatus(ch.get("finish_reason").asString());
            }
        }
    }

    private static Map<String, Object> toolFunction(ToolDefinition td) {
        boolean strict = td.strict() && td.parameters().strictCompatible();
        return obj(
                "name", td.name(),
                "description", td.description(),
                "parameters", td.parameters().toMap(),
                "strict", strict ? Boolean.TRUE : null);
    }

    private static void applyResponseFormat(Map<String, Object> body, ResponseFormat fmt) {
        if (fmt == null || fmt instanceof ResponseFormat.Text) return;
        if (fmt instanceof ResponseFormat.JsonObject) {
            body.put("response_format", Map.of("type", "json_object"));
            return;
        }
        ResponseFormat.JsonSchema js = (ResponseFormat.JsonSchema) fmt;
        boolean strict = js.strict() && js.schema().strictCompatible();
        Map<String, Object> inner = obj(
                "name",
                js.name(),
                "description",
                js.description() == null || js.description().isBlank() ? null : js.description(),
                "schema",
                js.schema().toMap(),
                "strict",
                strict);
        body.put("response_format", Map.of("type", "json_schema", "json_schema", inner));
    }

    private static List<Map<String, Object>> mapMessages(Prompt ctx, String provider) {
        List<Map<String, Object>> out = new ArrayList<>();
        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            out.add(Map.of("role", "system", "content", sanitize(sys)));
        }
        List<Message> messages = ctx.messages();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> out.add(mapUser(u));
                case Message.Assistant a -> {
                    String text = a.text();
                    String reasoning = Objects.equals(provider, a.provider()) ? extractReasoningContent(a) : null;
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
                        out.add(Map.of("role", "user", "content", mapParts(deferredMedia)));
                    }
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
                parts.add(Map.of("type", "text", "text", sanitize(t.text())));
            } else if (c instanceof Content.Image img) {
                String url =
                        img.isUrl() ? img.data() : ProtocolSupport.toDataUri(img.data(), img.mimeType(), "image/png");
                parts.add(Map.of("type", "image_url", "image_url", Map.of("url", url)));
            } else if (c instanceof Content.Document doc) {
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
                    String dataUri = ProtocolSupport.toDataUri(doc.data(), doc.mimeType(), "application/pdf");
                    parts.add(Map.of(
                            "type",
                            "file",
                            "file",
                            Map.of("filename", ProtocolSupport.defaultFilename(doc), "file_data", dataUri)));
                }
            }
        }
        return parts;
    }

    /**
     * Replays {@code reasoning_content} on Chat Completions assistant turns only when the same
     * provider originally streamed that exact field.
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
}
