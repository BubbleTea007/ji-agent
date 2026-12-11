package io.github.bubbletea007.ji.ai;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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
    private static final Set<Class<?>> INT_TYPES = Set.of(
            int.class,
            Integer.class,
            long.class,
            Long.class,
            short.class,
            Short.class,
            byte.class,
            Byte.class,
            BigInteger.class);
    private static final Map<String, Object> NULL_SCHEMA = Map.of("type", "null");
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
        return isStrictNode(map);
    }

    /** Validates an arbitrary parsed JSON value ({@code Map}, {@code List}, scalar, or {@code null}). */
    public List<String> validate(Object value) {
        List<String> errors = new ArrayList<>();
        validateNode(map, value, "$", errors);
        return errors;
    }

    /**
     * Validates tool call arguments directly on the Java map, applying lossless scalar coercion
     * (e.g. {@code "42"} → {@code 42L}, {@code "true"} → {@code true}) when unambiguous.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> validateToolArguments(String toolName, Map<String, Object> arguments) {
        Map<String, Object> raw = arguments == null ? Map.of() : arguments;
        Object coerced = coerceNode(map, raw);
        Map<String, Object> input = coerced instanceof Map<?, ?> m ? (Map<String, Object>) m : raw;
        List<String> errors = validate(input);
        if (!errors.isEmpty()) {
            throw new JiException(
                    JiException.Code.TOOL,
                    "Invalid arguments for tool '" + toolName + "': " + String.join("; ", errors));
        }
        return JsonCodec.immutableMap(input);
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
        return type == null ? EMPTY : derive(type, desc, new HashSet<>());
    }

    private static void addProperty(
            ObjectBuilder builder,
            String name,
            Class<?> rawType,
            Type genericType,
            AnnotatedElement element,
            Set<Class<?>> visiting) {
        boolean optional = rawType == Optional.class || hasNullableAnnotation(element);
        Description desc = element == null ? null : element.getAnnotation(Description.class);
        Schema propSchema = derive(unwrapOptional(genericType), desc == null ? null : desc.value(), visiting);
        if (optional) builder.optional(name, propSchema);
        else builder.required(name, propSchema);
    }

    private static boolean isOptionalType(Type t) {
        return Optional.class.equals(t)
                || (t instanceof ParameterizedType pt && Optional.class.equals(pt.getRawType()));
    }

    private static Type unwrapOptional(Type t) {
        if (Optional.class.equals(t)) return Object.class;
        return (t instanceof ParameterizedType pt
                        && Optional.class.equals(pt.getRawType())
                        && pt.getActualTypeArguments().length == 1)
                ? pt.getActualTypeArguments()[0]
                : t;
    }

    public static final class ObjectBuilder {
        private final Map<String, Object> props = new LinkedHashMap<>(), extra = new LinkedHashMap<>();
        private final List<String> required = new ArrayList<>();
        private String description;
        private Boolean additionalProperties = Boolean.FALSE;

        public ObjectBuilder description(String v) {
            description = v;
            return this;
        }

        public ObjectBuilder additionalProperties(Boolean v) {
            additionalProperties = v;
            return this;
        }

        public ObjectBuilder keyword(String k, Object v) {
            if (v == null) extra.remove(k);
            else extra.put(k, v);
            return this;
        }

        public ObjectBuilder property(String name, Type genericType, String description, boolean nullable) {
            Type target = Objects.requireNonNull(genericType, "genericType");
            boolean isNullable = nullable || isOptionalType(target);
            Schema schema = derive(unwrapOptional(target), description, new HashSet<>());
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

    private static Object coerceNode(Map<?, ?> schema, Object value) {
        if (value == null || schema == null) return value;
        if (schema.get("anyOf") instanceof List<?> variants) {
            for (Object variant : variants) {
                if (variant instanceof Map<?, ?> vo && matches(vo, value)) return value;
            }
            for (Object variant : variants) {
                if (variant instanceof Map<?, ?> vo && !"null".equals(vo.get("type"))) {
                    Object candidate = coerceNode(vo, value);
                    if (candidate != value && matches(vo, candidate)) return candidate;
                }
            }
            return value;
        }
        return switch (schema.get("type") instanceof String t ? t : "") {
            case "integer", "number", "boolean" -> coerceScalar((String) schema.get("type"), value);
            case "array" -> {
                if (value instanceof List<?> list && schema.get("items") instanceof Map<?, ?> itemSchema) {
                    List<Object> out = null;
                    for (int i = 0; i < list.size(); i++) {
                        Object orig = list.get(i), next = coerceNode(itemSchema, orig);
                        if (next != orig && out == null) out = new ArrayList<>(list);
                        if (out != null) out.set(i, next);
                    }
                    yield out != null ? out : value;
                }
                yield value;
            }
            case "object" -> {
                if (value instanceof Map<?, ?> map && schema.get("properties") instanceof Map<?, ?> props) {
                    Map<String, Object> out = null;
                    for (var e : map.entrySet()) {
                        String key = String.valueOf(e.getKey());
                        if (props.get(key) instanceof Map<?, ?> ps) {
                            Object orig = e.getValue(), next = coerceNode(ps, orig);
                            if (next != orig && out == null) {
                                out = new LinkedHashMap<>();
                                for (var copy : map.entrySet()) out.put(String.valueOf(copy.getKey()), copy.getValue());
                            }
                            if (out != null) out.put(key, next);
                        }
                    }
                    yield out != null ? out : value;
                }
                yield value;
            }
            default -> value;
        };
    }

    private static Object coerceScalar(String type, Object value) {
        if (!(value instanceof String raw)) return value;
        String s = raw.trim();
        if (s.isEmpty()) return value;
        return switch (type) {
            case "boolean" ->
                "true".equalsIgnoreCase(s) ? Boolean.TRUE : ("false".equalsIgnoreCase(s) ? Boolean.FALSE : value);
            case "integer" -> {
                try {
                    yield Long.valueOf(s);
                } catch (NumberFormatException ignored) {
                    try {
                        yield new BigInteger(s);
                    } catch (NumberFormatException ignored2) {
                        yield value;
                    }
                }
            }
            case "number" -> {
                try {
                    double d = Double.parseDouble(s);
                    yield Double.isFinite(d) ? d : value;
                } catch (NumberFormatException ignored) {
                    yield value;
                }
            }
            default -> value;
        };
    }

    private static boolean matches(Map<?, ?> schema, Object value) {
        List<String> check = new ArrayList<>();
        validateNode(schema, value, "$", check);
        return check.isEmpty();
    }

    private static Map<String, Object> nullableMap(Map<String, Object> src) {
        if (allowsNull(src)) return src;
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

    private static final Set<String> UNSUPPORTED_STRICT_KEYWORDS = Set.of(
            "oneOf",
            "allOf",
            "not",
            "$ref",
            "$defs",
            "definitions",
            "patternProperties",
            "minLength",
            "maxLength",
            "format",
            "minItems",
            "maxItems",
            "uniqueItems",
            "exclusiveMinimum",
            "exclusiveMaximum",
            "multipleOf",
            "const",
            "if",
            "then",
            "else",
            "dependentRequired",
            "dependentSchemas");

    private static boolean isStrictNode(Map<?, ?> node) {
        for (Object key : node.keySet()) {
            if (UNSUPPORTED_STRICT_KEYWORDS.contains(String.valueOf(key))) return false;
        }
        String type = node.get("type") instanceof String s ? s : "";
        if (type.isEmpty() && !node.containsKey("anyOf") && !node.containsKey("enum")) return false;
        if ("object".equals(type)) {
            if (!Boolean.FALSE.equals(node.get("additionalProperties"))) return false;
            Map<?, ?> props = node.get("properties") instanceof Map<?, ?> m ? m : Map.of();
            List<?> reqList = node.get("required") instanceof List<?> l ? l : List.of();
            Set<Object> req = new HashSet<>(reqList);
            if (req.size() != reqList.size() || req.size() != props.size() || !req.containsAll(props.keySet())) {
                return false;
            }
            for (Object v : props.values()) {
                if (!(v instanceof Map<?, ?> pm) || !isStrictNode(pm)) return false;
            }
        } else if ("array".equals(type)) {
            if (!(node.get("items") instanceof Map<?, ?> items) || !isStrictNode(items)) return false;
        }
        if (node.get("anyOf") instanceof List<?> variants) {
            if (variants.isEmpty()) return false;
            for (Object item : variants) {
                if (!(item instanceof Map<?, ?> vm) || !isStrictNode(vm)) return false;
            }
        }
        return true;
    }

    private static void validateNode(Map<?, ?> s, Object v, String p, List<String> err) {
        if (s.get("anyOf") instanceof List<?> variants) {
            for (Object variant : variants) {
                if (variant instanceof Map<?, ?> vo && matches(vo, v)) return;
            }
            err.add(p + ": does not match any schema variant");
            return;
        }
        if (s.get("enum") instanceof List<?> allowed && allowed.stream().noneMatch(a -> jsonEquals(a, v))) {
            err.add(p + ": " + v + " is not in enum");
        }
        switch (s.get("type") instanceof String t ? t : "") {
            case "null" -> {
                if (v != null) err.add(p + ": expected null");
            }
            case "boolean" -> {
                if (!(v instanceof Boolean)) err.add(p + ": expected boolean");
            }
            case "string" -> {
                if (!(v instanceof String str)) {
                    err.add(p + ": expected string");
                } else if (s.get("pattern") instanceof String pat) {
                    try {
                        if (!BoundedRegex.find(pat, str)) err.add(p + ": does not match pattern");
                    } catch (IllegalArgumentException ignored) {
                        err.add(p + ": invalid regex pattern");
                    } catch (BoundedRegex.RegexTimeoutException ignored) {
                        err.add(p + ": regex pattern evaluation timed out");
                    }
                }
            }
            case "integer" -> {
                if (!isIntegral(v)) err.add(p + ": expected integer");
                else checkBounds(s, ((Number) v).doubleValue(), p, err);
            }
            case "number" -> {
                if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) err.add(p + ": expected number");
                else checkBounds(s, n.doubleValue(), p, err);
            }
            case "array" -> {
                if (!(v instanceof List<?> list)) err.add(p + ": expected array");
                else if (s.get("items") instanceof Map<?, ?> is) {
                    for (int i = 0; i < list.size(); i++) validateNode(is, list.get(i), p + "[" + i + "]", err);
                }
            }
            case "object" -> {
                if (!(v instanceof Map<?, ?> map)) {
                    err.add(p + ": expected object");
                    return;
                }
                Map<?, ?> props = s.get("properties") instanceof Map<?, ?> m ? m : Map.of();
                Set<String> missing = new HashSet<>();
                if (s.get("required") instanceof List<?> reqList) {
                    for (Object item : reqList) {
                        String f = String.valueOf(item);
                        boolean nullable = props.get(f) instanceof Map<?, ?> ps && allowsNull(ps);
                        if ((!map.containsKey(f) || map.get(f) == null) && !nullable) {
                            err.add(p + ": missing required '" + f + "'");
                            missing.add(f);
                        }
                    }
                }
                Object add = s.get("additionalProperties");
                for (var e : map.entrySet()) {
                    String key = String.valueOf(e.getKey());
                    if (missing.contains(key)) continue;
                    if (props.get(key) instanceof Map<?, ?> ps) validateNode(ps, e.getValue(), p + "." + key, err);
                    else if (Boolean.FALSE.equals(add)) err.add(p + ": unexpected property '" + key + "'");
                    else if (add instanceof Map<?, ?> as) validateNode(as, e.getValue(), p + "." + key, err);
                }
            }
            default -> {}
        }
    }

    private static boolean allowsNull(Map<?, ?> s) {
        if ("null".equals(s.get("type"))) return true;
        if (s.get("anyOf") instanceof List<?> list) {
            return list.stream().anyMatch(item -> item instanceof Map<?, ?> m && "null".equals(m.get("type")));
        }
        return false;
    }

    private static boolean isIntegral(Object v) {
        if (v == null) return false;
        if (INT_TYPES.contains(v.getClass())) return true;
        if (v instanceof BigDecimal bd) return bd.stripTrailingZeros().scale() <= 0;
        if (v instanceof Double d) return Double.isFinite(d) && Math.rint(d) == d;
        if (v instanceof Float f) return Float.isFinite(f) && Math.rint(f) == f;
        return false;
    }

    private static boolean jsonEquals(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString())) == 0;
        }
        return Objects.equals(a, b);
    }

    private static void checkBounds(Map<?, ?> s, double val, String p, List<String> err) {
        if (s.get("minimum") instanceof Number min && val < min.doubleValue()) err.add(p + ": below minimum");
        if (s.get("maximum") instanceof Number max && val > max.doubleValue()) err.add(p + ": above maximum");
    }

    private static Schema primitive(String type, String desc) {
        return new Schema(JsonCodec.obj("type", type, "description", blankNull(desc)));
    }

    private static Schema recordSchema(Class<?> recordType, String overrideDesc, Set<Class<?>> visiting) {
        Description ann = recordType.getAnnotation(Description.class);
        String desc = overrideDesc != null && !overrideDesc.isBlank()
                ? overrideDesc
                : (ann != null && !ann.value().isBlank() ? ann.value() : null);
        if (!visiting.add(recordType))
            return object().description(desc).additionalProperties(null).build();
        try {
            ObjectBuilder b = object().description(desc);
            for (RecordComponent c : recordType.getRecordComponents()) {
                addProperty(b, c.getName(), c.getType(), c.getGenericType(), c, visiting);
            }
            return b.build();
        } finally {
            visiting.remove(recordType);
        }
    }

    private static Schema derive(Type type, String desc, Set<Class<?>> visiting) {
        if (type instanceof WildcardType wt && wt.getUpperBounds().length > 0) {
            return derive(wt.getUpperBounds()[0], desc, visiting);
        }
        if (isOptionalType(type)) {
            return new Schema(
                    nullableMap(derive(unwrapOptional(type), desc, visiting).toMap()));
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            Type[] args = pt.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(raw)) {
                return array(desc, args.length == 1 ? derive(args[0], null, visiting) : null);
            }
            if (Map.class.isAssignableFrom(raw)) {
                ObjectBuilder b = object().description(desc).additionalProperties(null);
                if (args.length == 2)
                    b.keyword(
                            "additionalProperties",
                            derive(args[1], null, visiting).toMap());
                return b.build();
            }
            return deriveClass(raw, desc, visiting);
        }
        return type instanceof Class<?> c ? deriveClass(c, desc, visiting) : EMPTY;
    }

    private static Schema deriveClass(Class<?> c, String desc, Set<Class<?>> visiting) {
        if (c == String.class
                || CharSequence.class.isAssignableFrom(c)
                || c == UUID.class
                || c == URI.class
                || TemporalAccessor.class.isAssignableFrom(c)) return string(desc);
        if (INT_TYPES.contains(c)) return integer(desc);
        if (c == double.class || c == float.class || Number.class.isAssignableFrom(c)) return number(desc);
        if (c == boolean.class || c == Boolean.class) return bool(desc);
        if (c.isEnum()) {
            return enumeration(
                    desc,
                    Arrays.stream(c.getEnumConstants())
                            .map(e -> ((Enum<?>) e).name())
                            .toList());
        }
        if (c.isArray()) return array(desc, derive(c.getComponentType(), null, visiting));
        if (Collection.class.isAssignableFrom(c)) return array(desc, null);
        if (c.isRecord()) return recordSchema(c, desc, visiting);
        return object().description(desc).additionalProperties(null).build();
    }

    private static boolean hasNullableAnnotation(AnnotatedElement element) {
        return element != null
                && Arrays.stream(element.getAnnotations())
                        .anyMatch(a -> "Nullable".equals(a.annotationType().getSimpleName()));
    }

    private static String blankNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
