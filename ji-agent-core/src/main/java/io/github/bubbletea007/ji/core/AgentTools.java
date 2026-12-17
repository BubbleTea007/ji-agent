package io.github.bubbletea007.ji.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;

/**
 * Proxy-safe declarative {@link Tool} method scanner turning any plain Java object or Spring AOP
 * proxy (JDK dynamic proxy or CGLIB subclass proxy) into {@link AgentTool}s.
 */
public final class AgentTools {
    private AgentTools() {}

    /** Returns true if {@code type}, any superclass, or any transitively implemented interface declares a {@link Tool} method. */
    public static boolean hasAnnotatedMethod(Class<?> type) {
        if (type == null) return false;
        for (Method m : type.getMethods()) {
            if (!m.isBridge() && !m.isSynthetic() && findAnnotated(type, m) != null) return true;
        }
        return false;
    }

    public static List<AgentTool<?>> from(Object target) {
        List<AgentTool<?>> tools = discover(target);
        if (tools.isEmpty()) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "No @Tool-annotated public methods found on "
                            + target.getClass().getName());
        }
        return tools;
    }

    public static List<AgentTool<?>> discover(Object target) {
        Objects.requireNonNull(target, "target");
        return discover(target, target.getClass());
    }

    /**
     * Discovers {@link Tool} methods using {@code metadataType} for annotation inspection while
     * invoking methods through {@code target}. Useful for JDK dynamic proxies where {@code @Tool}
     * lives on the target implementation class rather than the proxied interface.
     */
    public static List<AgentTool<?>> discover(Object target, Class<?> metadataType) {
        Objects.requireNonNull(target, "target");
        Class<?> metaClass = metadataType == null ? target.getClass() : metadataType;
        Class<?> proxyClass = target.getClass();
        Map<String, AgentTool<?>> byName = new LinkedHashMap<>();
        Method[] methods = metaClass.getMethods();
        Arrays.sort(
                methods,
                Comparator.comparing(Method::getName).thenComparing(m -> Arrays.toString(m.getParameterTypes())));
        for (Method m : methods) {
            if (m.isBridge() || m.isSynthetic()) continue;
            Method meta = findAnnotated(metaClass, m);
            if (meta == null) continue;
            Method invocable = resolveInvocableOnTarget(proxyClass, metaClass, m, meta);
            AgentTool<Map<String, Object>> tool = bind(target, invocable, meta, meta.getAnnotation(Tool.class));
            if (byName.putIfAbsent(tool.name(), tool) != null) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Duplicate @Tool name '" + tool.name() + "' on " + metaClass.getName());
            }
        }
        return List.copyOf(byName.values());
    }

    private static Method resolveInvocableOnTarget(
            Class<?> targetClass, Class<?> metaClass, Method concrete, Method meta) {
        if (targetClass == metaClass || metaClass.isAssignableFrom(targetClass)) {
            return resolveInvocable(concrete, meta);
        }
        try {
            return resolveInvocable(targetClass.getMethod(concrete.getName(), concrete.getParameterTypes()), meta);
        } catch (NoSuchMethodException e) {
            for (Method candidate : targetClass.getMethods()) {
                if (!candidate.isBridge()
                        && !candidate.isSynthetic()
                        && candidate.getName().equals(concrete.getName())
                        && candidate.getParameterCount() == concrete.getParameterCount()
                        && isErasureMatch(candidate.getParameterTypes(), concrete.getParameterTypes())) {
                    return resolveInvocable(candidate, meta);
                }
            }
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "@Tool method '" + concrete.getName() + "' on " + metaClass.getName()
                            + " is not exposed by proxy " + targetClass.getName()
                            + "; declare @Tool on the interface or use CGLIB class-based proxying",
                    e);
        }
    }

    private static Method resolveInvocable(Method concrete, Method meta) {
        if (Modifier.isPublic(concrete.getDeclaringClass().getModifiers())) return concrete;
        if (Modifier.isPublic(meta.getDeclaringClass().getModifiers())) return meta;
        concrete.setAccessible(true);
        return concrete;
    }

    private static Method findAnnotated(Class<?> cls, Method m) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            Method found = findOnTypeOrInterfaces(cur, m.getName(), m.getParameterTypes());
            if (found != null) return found;
        }
        return null;
    }

    private static Method findOnTypeOrInterfaces(Class<?> type, String name, Class<?>[] paramTypes) {
        try {
            Method candidate = type.getMethod(name, paramTypes);
            if (candidate.isAnnotationPresent(Tool.class)) return candidate;
        } catch (NoSuchMethodException ignored) {
            // Also match erased generic interface/superclass signatures with the same name & arity
            for (Method candidate : type.getDeclaredMethods()) {
                if (candidate.isAnnotationPresent(Tool.class)
                        && candidate.getName().equals(name)
                        && candidate.getParameterCount() == paramTypes.length
                        && isErasureMatch(candidate.getParameterTypes(), paramTypes)) {
                    return candidate;
                }
            }
        }
        for (Class<?> iface : type.getInterfaces()) {
            Method found = findOnTypeOrInterfaces(iface, name, paramTypes);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean isErasureMatch(Class<?>[] declared, Class<?>[] actual) {
        for (int i = 0; i < declared.length; i++) {
            if (!declared[i].isAssignableFrom(actual[i])) return false;
        }
        return true;
    }

    private static AgentTool<Map<String, Object>> bind(Object target, Method invocable, Method meta, Tool ann) {
        String name = ann.name().isBlank() ? meta.getName() : ann.name().trim();
        Description dm = meta.getAnnotation(Description.class);
        String desc = !ann.description().isBlank()
                ? ann.description()
                : (!ann.value().isBlank() ? ann.value() : (dm != null ? dm.value() : ""));
        Parameter[] params = invocable.getParameterCount() == meta.getParameterCount()
                ? meta.getParameters()
                : invocable.getParameters();
        Parameter[] invocableParams = invocable.getParameters();
        String[] paramNames = new String[params.length];
        Schema.ObjectBuilder sb = Schema.object();
        for (int i = 0; i < params.length; i++) {
            Parameter metaParam = params[i];
            Parameter implParam = invocableParams[i];
            if (implParam.getType() != AgentTool.Context.class && implParam.getType() != RunContext.class) {
                String paramName = resolveParameterName(meta, metaParam, implParam);
                paramNames[i] = paramName;
                Description pd = metaParam.getAnnotation(Description.class);
                boolean nullable = implParam.getType() == Optional.class || isNullable(metaParam);
                sb.property(paramName, implParam.getParameterizedType(), pd == null ? null : pd.value(), nullable);
            }
        }
        AgentTool.Metadata metadata = new AgentTool.Metadata(
                new AgentTool.Annotations(ann.readOnly(), ann.destructive(), ann.idempotent(), ann.openWorld()),
                ann.exposure(),
                List.of(ann.promptGuidelines()));
        AgentTool<Map<String, Object>> tool = AgentTool.ofMap(name, desc, sb.build(), ann.strict(), (input, ctx) -> {
                    Object[] args = new Object[params.length];
                    for (int i = 0; i < params.length; i++) {
                        Parameter implParam = invocableParams[i];
                        if (implParam.getType() == AgentTool.Context.class) {
                            args[i] = ctx;
                            continue;
                        }
                        if (implParam.getType() == RunContext.class) {
                            args[i] = ctx.runContext();
                            continue;
                        }
                        Object raw = input.get(paramNames[i]);
                        Type gt = implParam.getParameterizedType();
                        if (implParam.getType() == Optional.class) {
                            Type inner = (gt instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1)
                                    ? pt.getActualTypeArguments()[0]
                                    : Object.class;
                            args[i] =
                                    raw == null ? Optional.empty() : Optional.ofNullable(JsonCodec.convert(raw, inner));
                        } else {
                            args[i] = raw == null ? null : JsonCodec.convert(raw, gt);
                        }
                    }
                    Object ret;
                    try {
                        ret = invocable.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        if (e.getCause() instanceof Exception ex) throw ex;
                        if (e.getCause() instanceof Error er) throw er;
                        throw new RuntimeException(e.getCause());
                    }
                    if (ret instanceof ToolResult tr) return tr;
                    if (ret == null) return ToolResult.text("OK");
                    if (ret instanceof CharSequence cs) return ToolResult.text(cs.toString());
                    return ToolResult.structured(ret);
                })
                .withMetadata(metadata);
        return switch (ann.concurrency()) {
            case AUTO -> tool;
            case PARALLEL -> tool.withConcurrency(AgentTool.ToolConcurrency.PARALLEL);
            case SEQUENTIAL -> tool.withConcurrency(AgentTool.ToolConcurrency.SEQUENTIAL);
        };
    }

    private static boolean isNullable(Parameter parameter) {
        return parameter != null
                && Arrays.stream(parameter.getAnnotations())
                        .anyMatch(a -> "Nullable".equals(a.annotationType().getSimpleName()));
    }

    private static String resolveParameterName(Method meta, Parameter metaParam, Parameter implParam) {
        if (metaParam.isNamePresent()) return metaParam.getName();
        if (implParam.isNamePresent()) return implParam.getName();
        throw new JiException(
                JiException.Code.INVALID_CONFIG,
                "Parameter names are missing on @Tool method "
                        + meta.getDeclaringClass().getName()
                        + "#"
                        + meta.getName()
                        + ". Compile with javac -parameters (Maven <parameters>true</parameters>, "
                        + "Gradle options.compilerArgs += \"-parameters\"), or use AgentTool.of(..., Record.class, ...).");
    }
}
