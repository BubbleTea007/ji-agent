package io.github.bubbletea007.ji.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/** Package-private wire-protocol helpers shared by OpenAI, Anthropic, and Gemini protocols. */
final class ProtocolSupport {
    private static final Set<String> RETRYABLE_TYPES = Set.of(
            "overloaded_error",
            "rate_limit_error",
            "api_error",
            "server_error",
            "upstream_error",
            "resource_exhausted",
            "unavailable",
            "internal");
    private static final Set<String> RETRYABLE_CODES = Set.of(
            "rate_limit_exceeded",
            "slow_down",
            "server_error",
            "upstream_error",
            "service_unavailable",
            "temporarily_unavailable",
            "429",
            "503");
    private static final List<String> RETRYABLE_PHRASES = List.of(
            "temporarily unavailable",
            "upstream sse",
            "request rate increased too quickly",
            "overloaded",
            "too many requests");

    private ProtocolSupport() {}

    static JiException streamError(String type, String code, String message) {
        boolean retryable = isRetryableStreamError(type, code, message);
        return new JiException(JiException.Code.PROVIDER, message, null, retryable, null);
    }

    /** Classifies transient inline SSE/gateway error frames eligible for pre-first-delta retry. */
    static boolean isRetryableStreamError(String type, String code, String message) {
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
        if (RETRYABLE_TYPES.contains(t) || RETRYABLE_CODES.contains(c)) return true;
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        for (String phrase : RETRYABLE_PHRASES) {
            if (m.contains(phrase)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    static void appendGroupedRole(
            List<Map<String, Object>> out, String role, String field, List<Map<String, Object>> items) {
        if (!out.isEmpty() && role.equals(out.getLast().get("role"))) {
            ((List<Map<String, Object>>) out.getLast().get(field)).addAll(items);
        } else {
            out.add(Map.of("role", role, field, new ArrayList<>(items)));
        }
    }

    static String toDataUri(String data, String mimeType, String fallbackMime) {
        if (data.regionMatches(true, 0, "data:", 0, 5)) return data;
        String mime = (mimeType == null || mimeType.isBlank()) ? fallbackMime : mimeType;
        return "data:" + mime + ";base64," + data;
    }

    static String toRawBase64(String data) {
        if (data.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = data.indexOf(',');
            if (comma >= 0) return data.substring(comma + 1);
        }
        return data;
    }

    static String defaultFilename(Content.Document doc) {
        if (!doc.filename().isBlank()) return doc.filename();
        return "application/pdf".equalsIgnoreCase(doc.mimeType()) ? "document.pdf" : "document";
    }

    static Usage parseOpenAiUsage(JsonNode u, String inK, String outK, String inD, String outD) {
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

    static Map<String, Object> mapOpenAiUser(
            Message.User u, java.util.function.Function<List<Content>, List<Map<String, Object>>> partMapper) {
        if (u.content().stream().allMatch(Content.Text.class::isInstance)) {
            return Map.of("role", "user", "content", JsonCodec.sanitize(u.text()));
        }
        return Map.of("role", "user", "content", partMapper.apply(u.content()));
    }

    static Map<String, Object> openAiJsonSchemaSpec(ChatOptions.ResponseFormat.JsonSchema js, boolean includeType) {
        boolean strict = js.strict() && js.schema().strictCompatible();
        return JsonCodec.obj(
                "type",
                includeType ? "json_schema" : null,
                "name",
                js.name(),
                "description",
                js.description() == null || js.description().isBlank() ? null : js.description(),
                "schema",
                js.schema().toMap(),
                "strict",
                strict);
    }
}
