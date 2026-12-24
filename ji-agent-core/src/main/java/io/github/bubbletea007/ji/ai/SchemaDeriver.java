package io.github.bubbletea007.ji.ai;

import java.lang.annotation.Annotation;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.net.URL;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAmount;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Package-private reflection-based {@link Schema} deriver supporting Java 21 records, generics, and TYPE_USE {@code @Nullable}. */
final class SchemaDeriver {
    private SchemaDeriver() {}

    static Schema derive(Type type, String desc) {
        return derive(type, desc, new HashSet<>(), Map.of());
    }

    static boolean isOptionalType(Type t) {
        return Optional.class.equals(t)
                || (t instanceof ParameterizedType pt && Optional.class.equals(pt.getRawType()));
    }

    static Type unwrapOptional(Type t) {
        if (Optional.class.equals(t)) return Object.class;
        return (t instanceof ParameterizedType pt
                        && Optional.class.equals(pt.getRawType())
                        && pt.getActualTypeArguments().length == 1)
                ? pt.getActualTypeArguments()[0]
                : t;
    }

    private static Schema derive(Type type, String desc, Set<Class<?>> visiting, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?> tv) {
            Type bound = bindings.get(tv);
            if (bound != null) return derive(bound, desc, visiting, bindings);
            Type[] upper = tv.getBounds();
            return upper.length > 0 && upper[0] != Object.class
                    ? derive(upper[0], desc, visiting, bindings)
                    : Schema.emptyObject();
        }
        if (type instanceof WildcardType wt && wt.getUpperBounds().length > 0) {
            return derive(wt.getUpperBounds()[0], desc, visiting, bindings);
        }
        if (type instanceof GenericArrayType gat) {
            return Schema.array(desc, derive(gat.getGenericComponentType(), null, visiting, bindings));
        }
        if (isOptionalType(type)) {
            return new Schema(Schema.nullableMap(
                    derive(unwrapOptional(type), desc, visiting, bindings).toMap()));
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw) {
            Type[] args = pt.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(raw)) {
                return Schema.array(desc, args.length == 1 ? derive(args[0], null, visiting, bindings) : null);
            }
            if (Map.class.isAssignableFrom(raw)) {
                Schema.ObjectBuilder b = Schema.object().description(desc).additionalProperties((Boolean) null);
                if (args.length == 2) {
                    b.additionalProperties(derive(args[1], null, visiting, bindings));
                }
                return b.build();
            }
            if (raw.isRecord()) {
                Map<TypeVariable<?>, Type> childBindings = new HashMap<>(bindings);
                TypeVariable<?>[] params = raw.getTypeParameters();
                for (int i = 0; i < Math.min(params.length, args.length); i++) {
                    childBindings.put(params[i], resolveType(args[i], bindings));
                }
                return recordSchema(raw, desc, visiting, childBindings);
            }
            return deriveClass(raw, desc, visiting, bindings);
        }
        return type instanceof Class<?> c ? deriveClass(c, desc, visiting, bindings) : Schema.emptyObject();
    }

    private static Type resolveType(Type t, Map<TypeVariable<?>, Type> bindings) {
        return t instanceof TypeVariable<?> tv && bindings.containsKey(tv) ? bindings.get(tv) : t;
    }

    private static Schema deriveClass(
            Class<?> c, String desc, Set<Class<?>> visiting, Map<TypeVariable<?>, Type> bindings) {
        if (c == String.class
                || c == char.class
                || c == Character.class
                || CharSequence.class.isAssignableFrom(c)
                || c == UUID.class
                || c == URI.class
                || c == URL.class
                || TemporalAccessor.class.isAssignableFrom(c)
                || TemporalAmount.class.isAssignableFrom(c)) return Schema.string(desc);
        if (SchemaValidator.INT_TYPES.contains(c)) return Schema.integer(desc);
        if (c == double.class || c == float.class || Number.class.isAssignableFrom(c)) return Schema.number(desc);
        if (c == boolean.class || c == Boolean.class) return Schema.bool(desc);
        if (c.isEnum()) {
            return Schema.enumeration(
                    desc,
                    Arrays.stream(c.getEnumConstants())
                            .map(e -> ((Enum<?>) e).name())
                            .toList());
        }
        if (c.isArray()) return Schema.array(desc, derive(c.getComponentType(), null, visiting, bindings));
        if (Collection.class.isAssignableFrom(c)) return Schema.array(desc, null);
        if (c.isRecord()) return recordSchema(c, desc, visiting, bindings);
        return Schema.object()
                .description(desc)
                .additionalProperties((Boolean) null)
                .build();
    }

    private static Schema recordSchema(
            Class<?> recordType, String overrideDesc, Set<Class<?>> visiting, Map<TypeVariable<?>, Type> bindings) {
        Description ann = recordType.getAnnotation(Description.class);
        String desc = overrideDesc != null && !overrideDesc.isBlank()
                ? overrideDesc
                : (ann != null && !ann.value().isBlank() ? ann.value() : null);
        if (!visiting.add(recordType)) {
            return Schema.object()
                    .description(desc)
                    .additionalProperties((Boolean) null)
                    .build();
        }
        try {
            Schema.ObjectBuilder b = Schema.object().description(desc);
            for (RecordComponent c : recordType.getRecordComponents()) {
                Type resolvedGeneric = resolveType(c.getGenericType(), bindings);
                boolean optional =
                        c.getType() == Optional.class || isOptionalType(resolvedGeneric) || hasNullableAnnotation(c);
                Description propDesc = c.getAnnotation(Description.class);
                Schema propSchema = derive(
                        unwrapOptional(resolvedGeneric),
                        propDesc == null ? null : propDesc.value(),
                        visiting,
                        bindings);
                if (optional) b.optional(c.getName(), propSchema);
                else b.required(c.getName(), propSchema);
            }
            return b.build();
        } finally {
            visiting.remove(recordType);
        }
    }

    private static boolean hasNullableAnnotation(RecordComponent component) {
        if (component == null) return false;
        if (hasNullable(component.getAnnotations())) return true;
        return component.getAnnotatedType() != null
                && hasNullable(component.getAnnotatedType().getAnnotations());
    }

    private static boolean hasNullable(Annotation[] annotations) {
        for (Annotation a : annotations) {
            if ("Nullable".equals(a.annotationType().getSimpleName())) return true;
        }
        return false;
    }
}
