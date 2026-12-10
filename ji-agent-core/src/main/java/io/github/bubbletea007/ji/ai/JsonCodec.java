package io.github.bubbletea007.ji.ai;

import java.lang.reflect.Type;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Public JSON serialization and conversion bridge for {@code ji-agent} modules without exposing any
 * underlying Jackson types in public API signatures.
 */
public final class JsonCodec {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .changeDefaultPropertyInclusion(i -> i.withValueInclusion(JsonInclude.Include.NON_NULL))
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .build();

    private JsonCodec() {}

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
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

    static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] != null) m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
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
}
