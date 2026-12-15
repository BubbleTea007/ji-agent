package io.github.bubbletea007.ji.ai;

import java.lang.reflect.Array;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.ChatOptions.ResponseFormat;

/**
 * Captures generic Java types (such as {@code List<Item>}) at runtime and provides canonical
 * strict-first JSON Schema derivation plus structured-output validation/decoding.
 */
public abstract class TypeToken<T> {
    private final Type type;
    private volatile FormatSpec cachedSpec;

    private record FormatSpec(ResponseFormat.JsonSchema format, boolean wrapped) {}

    protected TypeToken() {
        Type superType = getClass().getGenericSuperclass();
        if (!(superType instanceof ParameterizedType pt)) {
            throw new IllegalArgumentException("TypeToken must specify a concrete type parameter");
        }
        this.type = pt.getActualTypeArguments()[0];
    }

    private TypeToken(Type type) {
        this.type = Objects.requireNonNull(type, "type");
    }

    public static <T> TypeToken<T> of(Class<T> rawType) {
        return new TypeToken<T>(rawType) {};
    }

    public static TypeToken<?> of(Type type) {
        return new TypeToken<Object>(type) {};
    }

    public Type type() {
        return type;
    }

    public Class<?> rawType() {
        return rawClass(type);
    }

    /** Returns the cached canonical {@link ResponseFormat.JsonSchema} derived from this type. */
    public ResponseFormat.JsonSchema jsonSchema() {
        return spec().format();
    }

    /** Parses and validates a model reply against this type's schema into {@code T}. */
    public T parse(Message.Assistant reply) {
        Objects.requireNonNull(reply, "reply");
        if (reply.isRefusal()) {
            throw new JiException(
                    JiException.Code.GUARDRAIL,
                    reply.errorMessage() != null && !reply.errorMessage().isBlank()
                            ? "Model refused structured output request: " + reply.errorMessage()
                            : "Model refused structured output request");
        }
        if (reply.isError()) {
            var code = reply.stopReason() == StopReason.ABORTED ? JiException.Code.ABORTED : JiException.Code.PROVIDER;
            throw new JiException(
                    code, reply.errorMessage() != null ? reply.errorMessage() : "Model stopped: " + reply.stopReason());
        }
        String raw = stripFences(reply.text());
        if (raw.isEmpty()) {
            throw new JiException(JiException.Code.INVALID_JSON, "Model returned empty structured output");
        }
        return convert(JsonCodec.read(raw, Object.class));
    }

    /** Parses and validates a structured tool argument map against this type's schema into {@code T}. */
    public T parseMap(Map<String, Object> arguments) {
        return convert(arguments == null ? Map.of() : arguments);
    }

    private FormatSpec spec() {
        FormatSpec s = cachedSpec;
        if (s != null) return s;
        Class<?> raw = rawType();
        String name = raw.getSimpleName().replaceAll("[^a-zA-Z0-9_-]", "_");
        if (name.isBlank()) name = "structured_output";
        if (name.length() > 64) name = name.substring(0, 64);
        Description d = raw.getAnnotation(Description.class);
        String desc = d == null || d.value().isBlank() ? null : d.value();
        Schema base = Schema.fromType(type, desc);
        boolean wrapped = !base.isObject();
        Schema root = wrapped
                ? Schema.object().description(desc).required("value", base).build()
                : base;
        s = new FormatSpec(new ResponseFormat.JsonSchema(name, desc, root, root.strictCompatible()), wrapped);
        cachedSpec = s;
        return s;
    }

    private T convert(Object value) {
        FormatSpec s = spec();
        List<String> errors = s.format().schema().validate(value);
        if (!errors.isEmpty()) {
            throw new JiException(
                    JiException.Code.INVALID_JSON,
                    "Structured output failed schema validation: " + String.join("; ", errors));
        }
        Object target = s.wrapped() && value instanceof Map<?, ?> m && m.containsKey("value") ? m.get("value") : value;
        if (target == null && rawType() == java.util.Optional.class) {
            @SuppressWarnings("unchecked")
            T empty = (T) java.util.Optional.empty();
            return empty;
        }
        return JsonCodec.convert(target, type);
    }

    private static Class<?> rawClass(Type t) {
        if (t instanceof Class<?> c) return c;
        if (t instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) return c;
        if (t instanceof GenericArrayType gat)
            return Array.newInstance(rawClass(gat.getGenericComponentType()), 0).getClass();
        return Object.class;
    }

    private static String stripFences(String text) {
        if (text == null) return "";
        String t = text.trim();
        int open = t.indexOf("```");
        if (open >= 0) {
            int close = t.lastIndexOf("```");
            if (close > open) {
                String inner = t.substring(open + 3, close);
                int nl = inner.indexOf('\n');
                if (nl >= 0) {
                    inner = inner.substring(nl + 1);
                } else {
                    int start = 0;
                    while (start < inner.length() && Character.isLetterOrDigit(inner.charAt(start))) start++;
                    inner = inner.substring(start);
                }
                return inner.trim();
            }
        }
        return t;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof TypeToken<?> other && Objects.equals(type, other.type);
    }

    @Override
    public int hashCode() {
        return type.hashCode();
    }

    @Override
    public String toString() {
        return "TypeToken[" + type.getTypeName() + "]";
    }
}
