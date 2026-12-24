package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import tools.jackson.databind.JsonNode;

import io.github.bubbletea007.ji.ai.ChatOptions.ResponseFormat;
import io.github.bubbletea007.ji.ai.ChatOptions.ToolChoice;

import static io.github.bubbletea007.ji.ai.JsonCodec.obj;
import static io.github.bubbletea007.ji.ai.JsonCodec.sanitize;

/**
 * Stateless, package-private Google Gemini REST streaming wire protocol ({@code v1beta}
 * {@code streamGenerateContent?alt=sse}), supporting {@code thinkingLevel}/{@code thoughtSignature},
 * standard JSON Schema tools ({@code parametersJsonSchema}) and structured outputs
 * ({@code responseJsonSchema}), and multimodal inputs.
 */
final class GeminiProtocol implements HttpChatModel.Protocol {
    private final ModelInfo info;

    GeminiProtocol(ModelInfo info) {
        this.info = info;
    }

    @Override
    public URI endpoint(String baseUrl) {
        String id = info.id().startsWith("models/") ? info.id().substring("models/".length()) : info.id();
        String encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(baseUrl + "/models/" + encodedId + ":streamGenerateContent?alt=sse");
    }

    @Override
    public Map<String, Object> buildBody(ChatModel.Request request) {
        Prompt ctx = request.prompt();
        ChatOptions opts = request.options();
        Map<String, Object> body = new LinkedHashMap<>();

        String sys = ctx.effectiveSystemPrompt();
        if (!sys.isEmpty()) {
            body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", sanitize(sys)))));
        }
        body.put("contents", mapMessages(ctx.messages(), info.provider()));

        if (!ctx.tools().isEmpty()) {
            List<Map<String, Object>> decls = new ArrayList<>(ctx.tools().size());
            for (ToolDefinition td : ctx.tools()) {
                decls.add(obj(
                        "name", td.name(),
                        "description", td.description(),
                        "parametersJsonSchema", td.parameters().toMap()));
            }
            body.put("tools", List.of(Map.of("functionDeclarations", decls)));
        }

        if (opts.toolChoice() != null) {
            Map<String, Object> fc = switch (opts.toolChoice()) {
                case ToolChoice.Auto ignored -> Map.of("mode", "AUTO");
                case ToolChoice.None ignored -> Map.of("mode", "NONE");
                case ToolChoice.Required ignored -> Map.of("mode", "ANY");
                case ToolChoice.Specific s -> Map.of("mode", "ANY", "allowedFunctionNames", List.of(s.name()));
            };
            body.put("toolConfig", Map.of("functionCallingConfig", fc));
        }

        Map<String, Object> genCfg = buildGenerationConfig(opts);
        if (!genCfg.isEmpty()) body.put("generationConfig", genCfg);
        return body;
    }

    @Override
    public void onSseEvent(AssistantStream stream, String eventType, String data) {
        JsonNode ev = JsonCodec.parse(data);
        if (ev.hasNonNull("error")) {
            JsonNode err = ev.path("error");
            throw ProtocolSupport.streamError(
                    err.path("status").asString(""),
                    err.path("code").asString(""),
                    err.path("message").asString("Gemini stream error"));
        }
        if (ev.hasNonNull("modelVersion")) {
            stream.model(ev.get("modelVersion").asString(""));
        }
        if (ev.hasNonNull("usageMetadata")) {
            stream.usage(parseUsage(ev.get("usageMetadata")));
        }

        JsonNode candidates = ev.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            JsonNode feedback = ev.path("promptFeedback");
            if (feedback.hasNonNull("blockReason")) {
                stream.stopStatus("refusal");
                stream.error(
                        "Gemini blocked prompt: " + feedback.get("blockReason").asString(""));
            }
            return;
        }
        JsonNode cand = candidates.get(0);
        JsonNode parts = cand.path("content").path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                handlePart(stream, part);
            }
        }
        if (cand.hasNonNull("finishReason")) {
            String reason = cand.get("finishReason").asString("");
            switch (reason) {
                case "STOP" -> stream.stopStatus("stop");
                case "MAX_TOKENS" -> stream.stopStatus("length");
                case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> {
                    stream.stopStatus("refusal");
                    stream.error("Gemini refused response: " + reason);
                }
                case "MALFORMED_FUNCTION_CALL" -> {
                    stream.stopStatus("error");
                    stream.error("Gemini stopped: " + reason);
                }
                default -> {
                    if (!reason.isBlank()) stream.stopStatus("stop");
                }
            }
        }
    }

    private void handlePart(AssistantStream stream, JsonNode part) {
        String thoughtSig = part.hasNonNull("thoughtSignature")
                ? part.get("thoughtSignature").asString("")
                : null;
        if (part.path("thought").asBoolean(false)) {
            stream.startThinking();
            String text = part.path("text").asString("");
            if (!text.isEmpty()) stream.thinking(text);
            if (thoughtSig != null && !thoughtSig.isEmpty()) stream.setThinkingSignature(thoughtSig);
            return;
        }
        if (part.hasNonNull("functionCall")) {
            if (thoughtSig != null && !thoughtSig.isEmpty()) {
                // Preserve functionCall thoughtSignature as a redacted marker right before the call.
                stream.redactedThinking(thoughtSig);
            }
            JsonNode fc = part.get("functionCall");
            String id = fc.hasNonNull("id") ? fc.get("id").asString("") : null;
            String name = fc.path("name").asString("");
            Map<String, Object> args = decodeArgs(fc.get("args"));
            stream.addToolCall(id, name, args);
            return;
        }
        if (part.hasNonNull("text")) {
            if (thoughtSig != null && !thoughtSig.isEmpty()) {
                if (!stream.setThinkingSignature(thoughtSig)) {
                    stream.redactedThinking(thoughtSig);
                }
            }
            stream.text(part.get("text").asString(""));
        }
    }

    private Map<String, Object> buildGenerationConfig(ChatOptions opts) {
        Map<String, Object> cfg = obj(
                "maxOutputTokens", opts.maxTokens(),
                "temperature", opts.temperature(),
                "topP", opts.topP(),
                "stopSequences", opts.stopSequences().isEmpty() ? null : opts.stopSequences());

        Map<String, Object> thinkingCfg = buildThinkingConfig(opts);
        if (thinkingCfg != null) cfg.put("thinkingConfig", thinkingCfg);

        ResponseFormat fmt = opts.responseFormat();
        if (fmt instanceof ResponseFormat.JsonObject) {
            cfg.put("responseMimeType", "application/json");
        } else if (fmt instanceof ResponseFormat.JsonSchema js) {
            cfg.put("responseMimeType", "application/json");
            cfg.put("responseJsonSchema", js.schema().toMap());
        }
        return cfg;
    }

    private Map<String, Object> buildThinkingConfig(ChatOptions opts) {
        ThinkingLevel level = opts.thinkingLevel();
        if (level == null || !info.reasoning()) return null;
        // Gemini 3/4 cannot fully disable thinking and Gemini 4 rejects MINIMAL (400 INVALID_ARGUMENT);
        // LOW with includeThoughts=false is the lowest universally supported level.
        if (level == ThinkingLevel.OFF) {
            return Map.of("includeThoughts", false, "thinkingLevel", "LOW");
        }
        String geminiLevel = switch (level) {
            case OFF, MINIMAL, LOW -> "LOW";
            case MEDIUM -> "MEDIUM";
            case HIGH -> "HIGH";
            case XHIGH, MAX -> "XHIGH";
        };
        return Map.of("includeThoughts", true, "thinkingLevel", geminiLevel);
    }

    private static List<Map<String, Object>> mapMessages(List<Message> messages, String provider) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case Message.System ignored -> {}
                case Message.User u -> {
                    List<Map<String, Object>> parts = mapUserBlocks(u.content());
                    if (!parts.isEmpty()) ProtocolSupport.appendGroupedRole(out, "user", "parts", parts);
                }
                case Message.Assistant a -> {
                    List<Map<String, Object>> parts =
                            mapAssistantBlocks(a.content(), Objects.equals(provider, a.provider()));
                    if (!parts.isEmpty()) ProtocolSupport.appendGroupedRole(out, "model", "parts", parts);
                }
                case Message.ToolResult ignored -> {
                    List<Map<String, Object>> parts = new ArrayList<>();
                    while (i < messages.size() && messages.get(i) instanceof Message.ToolResult tr) {
                        String text = sanitize(tr.text());
                        Map<String, Object> respBody = tr.isError()
                                ? Map.of("error", text.isEmpty() ? "Tool error" : text)
                                : Map.of("output", text);
                        Map<String, Object> fnResp = obj(
                                "id",
                                tr.toolCallId().isBlank() ? null : tr.toolCallId(),
                                "name",
                                tr.toolName(),
                                "response",
                                respBody);
                        parts.add(Map.of("functionResponse", fnResp));
                        for (Content c : tr.content()) {
                            if (c instanceof Content.Image img) parts.add(mediaPart(img));
                            else if (c instanceof Content.Document doc) parts.add(documentPart(doc));
                        }
                        i++;
                    }
                    i--;
                    ProtocolSupport.appendGroupedRole(out, "user", "parts", parts);
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> mapUserBlocks(List<Content> blocks) {
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Content c : blocks) {
            if (c instanceof Content.Text t && !t.text().isEmpty()) {
                parts.add(Map.of("text", sanitize(t.text())));
            } else if (c instanceof Content.Image img) {
                parts.add(mediaPart(img));
            } else if (c instanceof Content.Document doc) {
                parts.add(documentPart(doc));
            }
        }
        return parts;
    }

    private static List<Map<String, Object>> mapAssistantBlocks(List<Content> blocks, boolean includeThinking) {
        List<Map<String, Object>> parts = new ArrayList<>();
        String pendingSig = null;
        for (int i = 0; i < blocks.size(); i++) {
            Content c = blocks.get(i);
            switch (c) {
                case Content.Thinking th -> {
                    if (!includeThinking) break;
                    boolean hasSig = th.signature() != null && !th.signature().isEmpty();
                    boolean nextTakesSig = i + 1 < blocks.size()
                            && (blocks.get(i + 1) instanceof Content.ToolCall
                                    || blocks.get(i + 1) instanceof Content.Text);
                    if (th.redacted() && hasSig && nextTakesSig) {
                        pendingSig = th.signature();
                    } else if (hasSig) {
                        parts.add(obj(
                                "thought",
                                true,
                                "text",
                                th.redacted() || th.thinking().isEmpty() ? null : sanitize(th.thinking()),
                                "thoughtSignature",
                                th.signature()));
                    }
                }
                case Content.Text t -> {
                    if (!t.text().isEmpty()) {
                        parts.add(obj("text", sanitize(t.text()), "thoughtSignature", pendingSig));
                        pendingSig = null;
                    }
                }
                case Content.Image img -> parts.add(mediaPart(img));
                case Content.Document doc -> parts.add(documentPart(doc));
                case Content.ToolCall tc -> {
                    Map<String, Object> fc = obj(
                            "id", tc.id().isBlank() ? null : tc.id(),
                            "name", tc.name(),
                            "args", tc.arguments());
                    parts.add(obj("functionCall", fc, "thoughtSignature", pendingSig));
                    pendingSig = null;
                }
            }
        }
        return parts;
    }

    private static Map<String, Object> mediaPart(Content.Image img) {
        if (img.isUrl()) {
            return Map.of(
                    "fileData",
                    obj("mimeType", img.mimeType().isBlank() ? null : img.mimeType(), "fileUri", img.data()));
        }
        return Map.of(
                "inlineData", Map.of("mimeType", img.mimeType(), "data", ProtocolSupport.toRawBase64(img.data())));
    }

    private static Map<String, Object> documentPart(Content.Document doc) {
        String mime = doc.mimeType().isBlank() ? "application/pdf" : doc.mimeType();
        if (doc.isUrl()) {
            return Map.of("fileData", obj("mimeType", mime, "fileUri", doc.data()));
        }
        return Map.of("inlineData", Map.of("mimeType", mime, "data", ProtocolSupport.toRawBase64(doc.data())));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodeArgs(JsonNode argsNode) {
        if (argsNode == null || argsNode.isNull() || !argsNode.isObject()) return Map.of();
        Map<String, Object> converted = JsonCodec.convert(argsNode, Map.class);
        return converted == null ? Map.of() : converted;
    }

    private static Usage parseUsage(JsonNode u) {
        long prompt = u.path("promptTokenCount").asLong(0);
        long cached = u.path("cachedContentTokenCount").asLong(0);
        long candidates = u.path("candidatesTokenCount").asLong(0);
        long thoughts = u.path("thoughtsTokenCount").asLong(0);
        long output = candidates + thoughts;
        long total = u.path("totalTokenCount").asLong(prompt + output);
        return new Usage(Math.max(0, prompt - cached), output, cached, 0, thoughts, total);
    }
}
