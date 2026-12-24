package io.github.bubbletea007.ji.ai;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Package-private JSON Schema strictness checker, lossless scalar coercer, and pure-Map validator. */
final class SchemaValidator {
    static final Set<Class<?>> INT_TYPES = Set.of(
            int.class,
            Integer.class,
            long.class,
            Long.class,
            short.class,
            Short.class,
            byte.class,
            Byte.class,
            BigInteger.class);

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

    private SchemaValidator() {}

    static boolean isStrictNode(Map<?, ?> node) {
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

    static Object coerceNode(Map<?, ?> schema, Object value) {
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
                if (value instanceof Map<?, ?> map) {
                    Map<?, ?> props = schema.get("properties") instanceof Map<?, ?> pm ? pm : Map.of();
                    Map<?, ?> addSchema = schema.get("additionalProperties") instanceof Map<?, ?> am ? am : null;
                    if (props.isEmpty() && addSchema == null) yield value;
                    Map<String, Object> out = null;
                    for (var e : map.entrySet()) {
                        String key = String.valueOf(e.getKey());
                        Map<?, ?> ps = props.get(key) instanceof Map<?, ?> m ? m : addSchema;
                        if (ps != null) {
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

    static void validateNode(Map<?, ?> s, Object v, String p, List<String> err) {
        if (s.get("anyOf") instanceof List<?> variants) {
            boolean matchedAny = false;
            for (Object variant : variants) {
                if (variant instanceof Map<?, ?> vo && matches(vo, v)) {
                    matchedAny = true;
                    break;
                }
            }
            if (!matchedAny) {
                err.add(p + ": does not match any schema variant");
                return;
            }
        }
        if (s.get("enum") instanceof List<?> allowed && allowed.stream().noneMatch(a -> jsonEquals(a, v))) {
            err.add(p + ": " + v + " is not in enum");
        }
        Object rawType = s.get("type");
        if (rawType instanceof List<?> typeList) {
            boolean matchedType = false;
            for (Object item : typeList) {
                if (item instanceof String t && matchesType(s, t, v)) {
                    matchedType = true;
                    break;
                }
            }
            if (!matchedType) {
                err.add(p + ": value does not match any type in " + typeList);
            } else if (v != null && typeList.size() > 1) {
                // Validate constraints for the matching concrete type (e.g. pattern, bounds, items, properties).
                for (Object item : typeList) {
                    if (item instanceof String t && !"null".equals(t) && matchesType(s, t, v)) {
                        validateTyped(s, t, v, p, err);
                        break;
                    }
                }
            }
            return;
        }
        validateTyped(s, rawType instanceof String t ? t : "", v, p, err);
    }

    private static boolean matchesType(Map<?, ?> s, String type, Object v) {
        return switch (type) {
            case "null" -> v == null;
            case "boolean" -> v instanceof Boolean;
            case "string" -> v instanceof String;
            case "integer" -> isIntegral(v);
            case "number" -> v instanceof Number n && Double.isFinite(n.doubleValue());
            case "array" -> v instanceof List<?>;
            case "object" -> v instanceof Map<?, ?>;
            default -> true;
        };
    }

    private static void validateTyped(Map<?, ?> s, String type, Object v, String p, List<String> err) {
        switch (type) {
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
                    } catch (JiException e) {
                        if (e.code() == JiException.Code.TIMEOUT) {
                            err.add(p + ": regex pattern evaluation timed out");
                        } else {
                            throw e;
                        }
                    }
                }
            }
            case "integer" -> {
                if (!isIntegral(v)) err.add(p + ": expected integer");
                else checkBounds(s, (Number) v, p, err);
            }
            case "number" -> {
                if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) err.add(p + ": expected number");
                else checkBounds(s, n, p, err);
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

    static boolean allowsNull(Map<?, ?> s) {
        Object type = s.get("type");
        if ("null".equals(type)) return true;
        if (type instanceof List<?> types && types.contains("null")) return true;
        if (s.get("anyOf") instanceof List<?> list) {
            return list.stream().anyMatch(item -> item instanceof Map<?, ?> m && allowsNull(m));
        }
        return false;
    }

    private static boolean matches(Map<?, ?> schema, Object value) {
        List<String> check = new ArrayList<>();
        validateNode(schema, value, "$", check);
        return check.isEmpty();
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
            double da = na.doubleValue();
            double db = nb.doubleValue();
            if (!Double.isFinite(da) || !Double.isFinite(db)) return false;
            try {
                return new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString())) == 0;
            } catch (NumberFormatException e) {
                return Double.compare(da, db) == 0;
            }
        }
        return Objects.equals(a, b);
    }

    private static void checkBounds(Map<?, ?> s, Number val, String p, List<String> err) {
        BigDecimal bd = toBigDecimal(val);
        if (s.get("minimum") instanceof Number min && compareNumbers(bd, val, min) < 0) {
            err.add(p + ": below minimum");
        }
        if (s.get("maximum") instanceof Number max && compareNumbers(bd, val, max) > 0) {
            err.add(p + ": above maximum");
        }
    }

    private static int compareNumbers(BigDecimal valBd, Number val, Number bound) {
        BigDecimal boundBd = toBigDecimal(bound);
        if (valBd != null && boundBd != null) return valBd.compareTo(boundBd);
        return Double.compare(val.doubleValue(), bound.doubleValue());
    }

    private static BigDecimal toBigDecimal(Number n) {
        if (n instanceof BigDecimal bd) return bd;
        if (n instanceof BigInteger bi) return new BigDecimal(bi);
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            return BigDecimal.valueOf(n.longValue());
        }
        double d = n.doubleValue();
        return Double.isFinite(d) ? new BigDecimal(n.toString()) : null;
    }
}
