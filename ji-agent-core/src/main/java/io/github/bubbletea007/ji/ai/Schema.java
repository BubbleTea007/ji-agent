package io.github.bubbletea007.ji.ai;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable JSON Schema value object with a canonical strict-first DSL, automatic Java 21
 * {@code record} / {@link Type} derivation, and zero-AST pure-Map validation.
 *
 * <p><strong>Supported validation subset:</strong> Validates strict-first LLM tool/structured-output
 * schemas ({@code type}, {@code properties}, {@code required}, {@code additionalProperties},
 * {@code items}, {@code enum}, {@code anyOf}, {@code pattern}, {@code minimum}/{@code maximum}).
 * Full Draft-2020-12 keywords such as {@code oneOf}, {@code allOf}, {@code $ref}, {@code minLength},
 * and {@code format} are preserved in {@link #toMap()} when supplied via {@link #fromMap(Map)} but
 * are not locally enforced by {@link #validate(Object)}.
 */
public final class Schema {
    static final Map<String, Object> NULL_SCHEMA = Map.of("type", "null");
    private static final Map<String, Object> EMPTY_OBJ =
            Map.of("type", "object", "properties", Map.of(), "required", List.of(), "additionalProperties", false);
    private static final Schema EMPTY = new Schema(Map.of());

    private final Map<String, Object> map;

    public Schema(Map<String, Object> map) {
        this.map = map == null || map.isEmpty() ? EMPTY_OBJ : JsonCodec.deepCopyMap(map);
    }

    /** Returns the immutable JSON Schema map representation. */
    public Map<String, Object> toMap() {
        return map;
    }

    public boolean isObject() {
        return "object".equals(map.get("type"));
    }

    /** Returns true when this schema satisfies provider strict-mode JSON Schema rules recursively. */
    public boolean strictCompatible() {
        return SchemaValidator.isStrictNode(map);
    }

    /** Validates an arbitrary parsed JSON value ({@code Map}, {@code List}, scalar, or {@code null}). */
    public List<String> validate(Object value) {
        List<String> errors = new ArrayList<>();
        SchemaValidator.validateNode(map, value, "$", errors);
        return List.copyOf(errors);
    }

    /**
     * Validates tool call arguments directly on the Java map, applying lossless scalar coercion
     * (e.g. {@code "42"} → {@code 42L}, {@code "true"} → {@code true}) when unambiguous.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> validateToolArguments(String toolName, Map<String, Object> arguments) {
        Map<String, Object> raw = arguments == null ? Map.of() : arguments;
        Object coerced = SchemaValidator.coerceNode(map, raw);
        Map<String, Object> input = coerced instanceof Map<?, ?> m ? (Map<String, Object>) m : raw;
        List<String> errors = validate(input);
        if (!errors.isEmpty()) {
            throw new JiException(
                    JiException.Code.TOOL,
                    "Invalid arguments for tool '" + toolName + "': " + String.join("; ", errors));
        }
        return JsonCodec.immutableMap(input);
    }

    /** Returns a copy of this schema with a {@code description} annotation. */
    public Schema description(String desc) {
        return withKeyword("description", blankNull(desc));
    }

    /** Returns a copy of this schema with a regex {@code pattern} constraint. */
    public Schema pattern(String regex) {
        Objects.requireNonNull(regex, "regex");
        return withKeyword("pattern", regex);
    }

    /** Returns a copy of this schema with an inclusive {@code minimum} numeric bound. */
    public Schema minimum(Number value) {
        Objects.requireNonNull(value, "value");
        return withKeyword("minimum", value);
    }

    /** Returns a copy of this schema with an inclusive {@code maximum} numeric bound. */
    public Schema maximum(Number value) {
        Objects.requireNonNull(value, "value");
        return withKeyword("maximum", value);
    }

    private Schema withKeyword(String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(map);
        copy.put(key, value);
        return new Schema(copy);
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof Schema other && Objects.equals(map, other.map));
    }

    @Override
    public int hashCode() {
        return Objects.hash(map);
    }

    @Override
    public String toString() {
        return "Schema" + map;
    }

    public static ObjectBuilder object() {
        return new ObjectBuilder();
    }

    public static Schema emptyObject() {
        return EMPTY;
    }

    public static Schema string() {
        return primitive("string", null);
    }

    public static Schema string(String desc) {
        return primitive("string", desc);
    }

    public static Schema integer() {
        return primitive("integer", null);
    }

    public static Schema integer(String desc) {
        return primitive("integer", desc);
    }

    public static Schema number() {
        return primitive("number", null);
    }

    public static Schema number(String desc) {
        return primitive("number", desc);
    }

    public static Schema bool() {
        return primitive("boolean", null);
    }

    public static Schema bool(String desc) {
        return primitive("boolean", desc);
    }

    public static Schema array(Schema items) {
        return array(null, items);
    }

    public static Schema array(String desc, Schema items) {
        return new Schema(JsonCodec.obj(
                "type", "array", "description", blankNull(desc), "items", items == null ? null : items.toMap()));
    }

    public static Schema enumeration(String... values) {
        return enumeration(null, List.of(values));
    }

    public static Schema enumeration(String desc, List<String> values) {
        return new Schema(JsonCodec.obj("type", "string", "description", blankNull(desc), "enum", List.copyOf(values)));
    }

    public static Schema anyOf(Schema... variants) {
        return new Schema(
                Map.of("anyOf", Arrays.stream(variants).map(Schema::toMap).toList()));
    }

    public static Schema fromMap(Map<String, Object> raw) {
        return raw == null || raw.isEmpty() ? EMPTY : new Schema(raw);
    }

    public static Schema fromType(Type type) {
        return fromType(type, null);
    }

    public static Schema fromType(Type type, String desc) {
        return type == null ? EMPTY : SchemaDeriver.derive(type, desc);
    }

    static Map<String, Object> nullableMap(Map<String, Object> src) {
        if (SchemaValidator.allowsNull(src)) return src;
        if (src.get("anyOf") instanceof List<?> list) {
            List<Object> variants = new ArrayList<>(list);
            variants.add(NULL_SCHEMA);
            Map<String, Object> copy = new LinkedHashMap<>(src);
            copy.put("anyOf", List.copyOf(variants));
            return copy;
        }
        Map<String, Object> inner = new LinkedHashMap<>(src);
        Object desc = inner.remove("description");
        return JsonCodec.obj("description", desc, "anyOf", List.of(inner, NULL_SCHEMA));
    }

    private static Schema primitive(String type, String desc) {
        return new Schema(JsonCodec.obj("type", type, "description", blankNull(desc)));
    }

    static String blankNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    public static final class ObjectBuilder {
        private final Map<String, Object> props = new LinkedHashMap<>();
        private final Map<String, Object> extra = new LinkedHashMap<>();
        private final List<String> required = new ArrayList<>();
        private String description;
        private Object additionalProperties = Boolean.FALSE;

        public ObjectBuilder description(String v) {
            description = v;
            return this;
        }

        public ObjectBuilder additionalProperties(Boolean v) {
            additionalProperties = v;
            return this;
        }

        public ObjectBuilder additionalProperties(Schema schema) {
            additionalProperties = schema == null ? null : schema.toMap();
            return this;
        }

        public ObjectBuilder keyword(String k, Object v) {
            if ("additionalProperties".equals(k)) {
                additionalProperties = v;
                return this;
            }
            if (v == null) extra.remove(k);
            else extra.put(k, v);
            return this;
        }

        public ObjectBuilder property(String name, Type genericType, String description, boolean nullable) {
            Type target = Objects.requireNonNull(genericType, "genericType");
            boolean isNullable = nullable || SchemaDeriver.isOptionalType(target);
            Schema schema = SchemaDeriver.derive(SchemaDeriver.unwrapOptional(target), description);
            return isNullable ? optional(name, schema) : required(name, schema);
        }

        public ObjectBuilder required(String name, Schema schema) {
            props.put(
                    Objects.requireNonNull(name, "name"),
                    Objects.requireNonNull(schema, "schema").toMap());
            if (!required.contains(name)) required.add(name);
            return this;
        }

        /** Declares an optional property in canonical strict-first form: {@code anyOf: [schema, null]} and required. */
        public ObjectBuilder optional(String name, Schema schema) {
            props.put(
                    Objects.requireNonNull(name, "name"),
                    nullableMap(Objects.requireNonNull(schema, "schema").toMap()));
            if (!required.contains(name)) required.add(name);
            return this;
        }

        public Schema build() {
            Map<String, Object> m = new LinkedHashMap<>(extra);
            m.putAll(JsonCodec.obj(
                    "type", "object",
                    "description", blankNull(description),
                    "properties", props,
                    "required", required,
                    "additionalProperties", additionalProperties));
            return new Schema(m);
        }
    }
}
