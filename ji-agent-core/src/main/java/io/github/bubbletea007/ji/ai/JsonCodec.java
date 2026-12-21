package io.github.bubbletea007.ji.ai;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Public JSON serialization and conversion bridge for {@code ji-agent} modules.
 *
 * <p>All built-in {@code ji.ai} domain types ({@link Message}, {@link Content}, {@link Usage},
 * {@link StopReason}, {@link ThinkingLevel}, {@link Schema}) are serialized and deserialized via
 * explicit, zero-reflection codecs—eliminating Jackson annotations, MixIns, and polymorphic
 * Map-serialization pitfalls. Reflection-backed databind conversion ({@link #convert},
 * {@link #read(String, Class)}, {@link #toMap}) is reserved solely for opt-in user DTO/record
 * bindings.
 */
public final class JsonCodec {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .changeDefaultPropertyInclusion(
                    i -> i.withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL))
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .addModule(buildCoreModule())
            .build();
    private static final JsonMapper CANONICAL_MAPPER = MAPPER.rebuild()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private JsonCodec() {}

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "JSON write failed: " + e.getMessage(), e);
        }
    }

    /** Writes JSON with deterministically sorted map keys (suitable for hashing and caching). */
    public static String writeCanonical(Object value) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "JSON write failed: " + e.getMessage(), e);
        }
    }

    public static <T> T read(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Invalid JSON: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> readMap(String json) {
        Object parsed = read(json, Object.class);
        if (parsed instanceof Map<?, ?> map) {
            return Collections.unmodifiableMap((Map<String, Object>) map);
        }
        throw new JiException(JiException.Code.INVALID_JSON, "Expected JSON object");
    }

    public static <T> T convert(Object source, Class<T> type) {
        return convert(source, (Type) type);
    }

    @SuppressWarnings("unchecked")
    public static <T> T convert(Object source, Type type) {
        try {
            return (T) MAPPER.convertValue(source, MAPPER.getTypeFactory().constructType(type));
        } catch (IllegalArgumentException | JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Type conversion failed: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> toMap(Object source) {
        if (source == null) return Map.of();
        try {
            Map<String, Object> m = MAPPER.convertValue(source, LinkedHashMap.class);
            return m == null ? Map.of() : Collections.unmodifiableMap(m);
        } catch (IllegalArgumentException | JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Map conversion failed: " + e.getMessage(), e);
        }
    }

    /** Builds a mutable insertion-ordered JSON object map, omitting any entries with {@code null} values. */
    public static Map<String, Object> obj(Object... kv) {
        if ((kv.length & 1) != 0) {
            throw new IllegalArgumentException("JsonCodec.obj requires an even number of key-value arguments");
        }
        Map<String, Object> m = new LinkedHashMap<>(kv.length / 2);
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i] == null) {
                throw new IllegalArgumentException("JsonCodec.obj key at index " + i + " must not be null");
            }
            if (kv[i + 1] != null) m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    /** Returns an unmodifiable shallow copy preserving JSON {@code null} values. */
    public static Map<String, Object> immutableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) return Map.of();
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /** Returns an unmodifiable deep copy of nested maps and lists preserving JSON {@code null} values. */
    public static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) return Map.of();
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> copy.put(k, deepCopy(v)));
        return Collections.unmodifiableMap(copy);
    }

    /** Reflection-free encoder for {@link Message} preserving the polymorphic {@code role} discriminator. */
    public static Map<String, Object> encodeMessage(Message message) {
        if (message == null) return null;
        return switch (message) {
            case Message.System s -> obj("role", "system", "text", s.text());
            case Message.User u -> obj("role", "user", "content", encodeContentList(u.content()));
            case Message.Assistant a ->
                obj(
                        "role",
                        "assistant",
                        "content",
                        encodeContentList(a.content()),
                        "provider",
                        a.provider(),
                        "model",
                        a.model(),
                        "usage",
                        encodeUsage(a.usage()),
                        "stopReason",
                        a.stopReason().json(),
                        "errorMessage",
                        a.errorMessage());
            case Message.ToolResult tr ->
                obj(
                        "role",
                        "toolResult",
                        "toolCallId",
                        tr.toolCallId(),
                        "toolName",
                        tr.toolName(),
                        "content",
                        encodeContentList(tr.content()),
                        "isError",
                        tr.isError());
        };
    }

    /** Reflection-free decoder for {@link Message} from a parsed JSON map. */
    public static Message decodeMessage(Object raw) {
        if (raw instanceof Message m) return m;
        Map<String, Object> m = requireObject(raw, "Message");
        String role = str(m.get("role"));
        if (role == null || role.isBlank()) {
            throw new JiException(JiException.Code.INVALID_JSON, "Message requires non-blank 'role'");
        }
        return switch (role) {
            case "system" -> decodeSystem(m);
            case "user" -> decodeUser(m);
            case "assistant" -> decodeAssistant(m);
            case "toolResult" -> decodeToolResult(m);
            default -> throw new JiException(JiException.Code.INVALID_JSON, "Unknown Message role: " + role);
        };
    }

    /** Reflection-free encoder for {@link Content} preserving the polymorphic {@code type} discriminator. */
    public static Map<String, Object> encodeContent(Content block) {
        if (block == null) return null;
        return switch (block) {
            case Content.Text t -> obj("type", "text", "text", t.text());
            case Content.Thinking th ->
                obj(
                        "type",
                        "thinking",
                        "thinking",
                        th.thinking(),
                        "signature",
                        th.signature(),
                        "redacted",
                        th.redacted());
            case Content.Image img -> obj("type", "image", "data", img.data(), "mimeType", img.mimeType());
            case Content.Document doc ->
                obj(
                        "type",
                        "document",
                        "data",
                        doc.data(),
                        "mimeType",
                        doc.mimeType(),
                        "filename",
                        doc.filename().isEmpty() ? null : doc.filename());
            case Content.ToolCall tc ->
                obj("type", "toolCall", "id", tc.id(), "name", tc.name(), "arguments", tc.arguments());
        };
    }

    /** Reflection-free decoder for {@link Content} from a parsed JSON map. */
    public static Content decodeContent(Object raw) {
        if (raw instanceof Content c) return c;
        Map<String, Object> m = requireObject(raw, "Content");
        String type = str(m.get("type"));
        if (type == null || type.isBlank()) {
            throw new JiException(JiException.Code.INVALID_JSON, "Content requires non-blank 'type'");
        }
        return switch (type) {
            case "text" -> decodeText(m);
            case "thinking" -> decodeThinking(m);
            case "image" -> decodeImage(m);
            case "document" -> decodeDocument(m);
            case "toolCall" -> decodeToolCall(m);
            default -> throw new JiException(JiException.Code.INVALID_JSON, "Unknown Content type: " + type);
        };
    }

    /** Reflection-free encoder for a list of {@link Content} blocks. */
    public static List<Map<String, Object>> encodeContentList(List<Content> blocks) {
        if (blocks == null) return null;
        List<Map<String, Object>> out = new ArrayList<>(blocks.size());
        for (Content b : blocks) out.add(encodeContent(b));
        return out;
    }

    /** Reflection-free decoder for a list of {@link Content} blocks (returns {@code null} for {@code null}). */
    public static List<Content> decodeContentList(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) {
            throw new JiException(JiException.Code.INVALID_JSON, "Expected JSON array of Content blocks");
        }
        List<Content> out = new ArrayList<>(list.size());
        for (Object item : list) out.add(decodeContent(item));
        return List.copyOf(out);
    }

    /** Reflection-free encoder for {@link Usage}. */
    public static Map<String, Object> encodeUsage(Usage usage) {
        if (usage == null) return null;
        return obj(
                "input", usage.input(),
                "output", usage.output(),
                "cacheRead", usage.cacheRead(),
                "cacheWrite", usage.cacheWrite(),
                "reasoning", usage.reasoning(),
                "totalTokens", usage.totalTokens());
    }

    /** Reflection-free decoder for {@link Usage} (returns {@code null} for {@code null}). */
    public static Usage decodeUsage(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Usage u) return u;
        Map<String, Object> m = requireObject(raw, "Usage");
        return new Usage(
                longVal(m.get("input")),
                longVal(m.get("output")),
                longVal(m.get("cacheRead")),
                longVal(m.get("cacheWrite")),
                longVal(m.get("reasoning")),
                longVal(m.get("totalTokens")));
    }

    private static Message.System decodeSystem(Map<String, Object> m) {
        return new Message.System(str(m.get("text")));
    }

    private static Message.User decodeUser(Map<String, Object> m) {
        List<Content> blocks = decodeContentList(m.get("content"));
        return new Message.User(blocks == null ? List.of() : blocks);
    }

    private static Message.Assistant decodeAssistant(Map<String, Object> m) {
        List<Content> blocks = decodeContentList(m.get("content"));
        return new Message.Assistant(
                blocks == null ? List.of() : blocks,
                str(m.get("provider")),
                str(m.get("model")),
                decodeUsage(m.get("usage")),
                StopReason.from(str(m.get("stopReason"))),
                str(m.get("errorMessage")));
    }

    private static Message.ToolResult decodeToolResult(Map<String, Object> m) {
        String id = requireStr(m, "toolCallId");
        String name = requireStr(m, "toolName");
        List<Content> blocks = decodeContentList(m.get("content"));
        return new Message.ToolResult(
                id, name, blocks == null ? List.of() : blocks, Boolean.TRUE.equals(m.get("isError")));
    }

    private static Content.Text decodeText(Map<String, Object> m) {
        return new Content.Text(str(m.get("text")));
    }

    private static Content.Thinking decodeThinking(Map<String, Object> m) {
        return new Content.Thinking(
                str(m.get("thinking")), str(m.get("signature")), Boolean.TRUE.equals(m.get("redacted")));
    }

    private static Content.Image decodeImage(Map<String, Object> m) {
        return new Content.Image(requireStr(m, "data"), requireStr(m, "mimeType"));
    }

    private static Content.Document decodeDocument(Map<String, Object> m) {
        String mime = str(m.get("mimeType"));
        String filename = str(m.get("filename"));
        return new Content.Document(requireStr(m, "data"), mime == null ? "" : mime, filename == null ? "" : filename);
    }

    @SuppressWarnings("unchecked")
    private static Content.ToolCall decodeToolCall(Map<String, Object> m) {
        Map<String, Object> args = m.get("arguments") instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
        return new Content.ToolCall(requireStr(m, "id"), requireStr(m, "name"), args);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireObject(Object raw, String typeName) {
        if (raw instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new JiException(JiException.Code.INVALID_JSON, "Expected JSON object for " + typeName);
    }

    private static String str(Object v) {
        return v instanceof String s ? s : null;
    }

    private static String requireStr(Map<String, Object> m, String key) {
        String s = str(m.get(key));
        if (s == null) throw new JiException(JiException.Code.INVALID_JSON, "Missing required string field: " + key);
        return s;
    }

    private static long longVal(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static Object deepCopy(Object v) {
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> nested = new LinkedHashMap<>();
            map.forEach((k, val) -> nested.put(String.valueOf(k), deepCopy(val)));
            return Collections.unmodifiableMap(nested);
        }
        return v instanceof List<?> list
                ? list.stream().map(JsonCodec::deepCopy).toList()
                : v;
    }

    static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new JiException(JiException.Code.INVALID_JSON, "Invalid JSON: " + e.getMessage(), e);
        }
    }

    static Map<String, Object> parseArguments(String rawJson) {
        Map<String, Object> parsed = tryParseObject(rawJson);
        return parsed != null ? parsed : Map.of();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> tryParseObject(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return null;
        try {
            Object parsed = MAPPER.readValue(rawJson, Object.class);
            return parsed instanceof Map<?, ?> m ? Collections.unmodifiableMap((Map<String, Object>) m) : null;
        } catch (JacksonException | IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Strips unpaired UTF-16 surrogates from outbound provider payloads. */
    static String sanitize(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = null;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                if (out != null) out.append(c).append(text.charAt(i + 1));
                i++;
            } else if (Character.isSurrogate(c)) {
                if (out == null) out = new StringBuilder(n).append(text, 0, i);
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? text : out.toString();
    }

    @SuppressWarnings("unchecked")
    private static SimpleModule buildCoreModule() {
        SimpleModule mod = new SimpleModule("ji-core");

        ValueSerializer<Message> msgSer = mapSerializer(JsonCodec::encodeMessage);
        mod.addSerializer(Message.class, msgSer);
        mod.addSerializer(Message.System.class, msgSer);
        mod.addSerializer(Message.User.class, msgSer);
        mod.addSerializer(Message.Assistant.class, msgSer);
        mod.addSerializer(Message.ToolResult.class, msgSer);
        mod.addDeserializer(Message.class, objectDeserializer(JsonCodec::decodeMessage));
        mod.addDeserializer(
                Message.System.class, objectDeserializer(raw -> decodeSystem(requireObject(raw, "Message.System"))));
        mod.addDeserializer(
                Message.User.class, objectDeserializer(raw -> decodeUser(requireObject(raw, "Message.User"))));
        mod.addDeserializer(
                Message.Assistant.class,
                objectDeserializer(raw -> decodeAssistant(requireObject(raw, "Message.Assistant"))));
        mod.addDeserializer(
                Message.ToolResult.class,
                objectDeserializer(raw -> decodeToolResult(requireObject(raw, "Message.ToolResult"))));

        ValueSerializer<Content> contentSer = mapSerializer(JsonCodec::encodeContent);
        mod.addSerializer(Content.class, contentSer);
        mod.addSerializer(Content.Text.class, contentSer);
        mod.addSerializer(Content.Thinking.class, contentSer);
        mod.addSerializer(Content.Image.class, contentSer);
        mod.addSerializer(Content.Document.class, contentSer);
        mod.addSerializer(Content.ToolCall.class, contentSer);
        mod.addDeserializer(Content.class, objectDeserializer(JsonCodec::decodeContent));
        mod.addDeserializer(
                Content.Text.class, objectDeserializer(raw -> decodeText(requireObject(raw, "Content.Text"))));
        mod.addDeserializer(
                Content.Thinking.class,
                objectDeserializer(raw -> decodeThinking(requireObject(raw, "Content.Thinking"))));
        mod.addDeserializer(
                Content.Image.class, objectDeserializer(raw -> decodeImage(requireObject(raw, "Content.Image"))));
        mod.addDeserializer(
                Content.Document.class,
                objectDeserializer(raw -> decodeDocument(requireObject(raw, "Content.Document"))));
        mod.addDeserializer(
                Content.ToolCall.class,
                objectDeserializer(raw -> decodeToolCall(requireObject(raw, "Content.ToolCall"))));

        mod.addSerializer(Usage.class, mapSerializer(JsonCodec::encodeUsage));
        mod.addDeserializer(Usage.class, objectDeserializer(JsonCodec::decodeUsage));

        mod.addSerializer(StopReason.class, new ValueSerializer<>() {
            @Override
            public void serialize(StopReason value, JsonGenerator gen, SerializationContext ctxt) {
                gen.writeString(value.json());
            }
        });
        mod.addDeserializer(StopReason.class, new ValueDeserializer<>() {
            @Override
            public StopReason deserialize(JsonParser p, DeserializationContext ctxt) {
                return StopReason.from(p.getValueAsString());
            }
        });

        mod.addSerializer(ThinkingLevel.class, new ValueSerializer<>() {
            @Override
            public void serialize(ThinkingLevel value, JsonGenerator gen, SerializationContext ctxt) {
                gen.writeString(value.json());
            }
        });
        mod.addDeserializer(ThinkingLevel.class, new ValueDeserializer<>() {
            @Override
            public ThinkingLevel deserialize(JsonParser p, DeserializationContext ctxt) {
                return ThinkingLevel.from(p.getValueAsString());
            }
        });

        mod.addSerializer(Schema.class, mapSerializer(Schema::toMap));
        mod.addDeserializer(Schema.class, objectDeserializer(raw -> {
            if (raw == null) return Schema.emptyObject();
            return Schema.fromMap(requireObject(raw, "Schema"));
        }));

        return mod;
    }

    private static <T> ValueSerializer<T> mapSerializer(java.util.function.Function<T, Map<String, Object>> encoder) {
        return new ValueSerializer<>() {
            @Override
            public void serialize(T value, JsonGenerator gen, SerializationContext ctxt) {
                ctxt.writeValue(gen, encoder.apply(value));
            }
        };
    }

    private static <T> ValueDeserializer<T> objectDeserializer(java.util.function.Function<Object, T> decoder) {
        return new ValueDeserializer<>() {
            @Override
            public T deserialize(JsonParser p, DeserializationContext ctxt) {
                Object raw = ctxt.readValue(p, Object.class);
                return decoder.apply(raw);
            }
        };
    }
}
