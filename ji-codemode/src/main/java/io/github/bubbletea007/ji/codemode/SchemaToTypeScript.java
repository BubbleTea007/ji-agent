package io.github.bubbletea007.ji.codemode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;

/**
 * Package-private converter translating {@link Schema} JSON Schema trees into compact TypeScript
 * declarations for the {@code codemode} prompt and in-script {@code api(name)} helper.
 */
final class SchemaToTypeScript {
    static final int DEFAULT_MAX_SCHEMA_CHARS = 8_000;
    private static final int MAX_DEPTH = 8;
    private static final Pattern JS_IDENT = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*$");
    private static final Set<String> RESERVED_WORDS = Set.of(
            "break",
            "case",
            "catch",
            "class",
            "const",
            "continue",
            "debugger",
            "default",
            "delete",
            "do",
            "else",
            "enum",
            "export",
            "extends",
            "false",
            "finally",
            "for",
            "function",
            "if",
            "import",
            "in",
            "instanceof",
            "new",
            "null",
            "return",
            "super",
            "switch",
            "this",
            "throw",
            "true",
            "try",
            "typeof",
            "var",
            "void",
            "while",
            "with",
            "yield",
            "let",
            "static",
            "implements",
            "interface",
            "package",
            "private",
            "protected",
            "public",
            "await");

    private SchemaToTypeScript() {}

    /** Converts an arbitrary tool name (e.g. {@code my-tool}) into a valid JavaScript identifier. */
    static String toJsIdentifier(String raw) {
        if (raw == null || raw.isBlank()) return "_tool";
        StringBuilder sb = new StringBuilder(raw.length() + 1);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok =
                    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '$';
            sb.append(ok ? c : '_');
        }
        if (Character.isDigit(sb.charAt(0))) sb.insert(0, '_');
        String ident = sb.toString();
        return RESERVED_WORDS.contains(ident) ? ident + "_" : ident;
    }

    static String renderDeclarations(List<CodeSandbox.ToolSpec> tools, int maxSchemaChars) {
        if (tools == null || tools.isEmpty()) return "";
        Set<String> usedIdents = new LinkedHashSet<>();
        StringBuilder sb = new StringBuilder();
        sb.append("declare const tools: {\n");
        for (CodeSandbox.ToolSpec tool : tools) {
            String desc = sanitizeSingleLine(tool.description());
            if (!desc.isEmpty()) {
                sb.append("  /** ").append(desc.replace("*/", "* /")).append(" */\n");
            }
            String base = toJsIdentifier(tool.name());
            String ident = base;
            int suffix = 2;
            while (!usedIdents.add(ident)) {
                ident = base + "_" + suffix++;
            }
            sb.append("  ").append(renderSignature(tool, ident, maxSchemaChars)).append('\n');
        }
        sb.append("};");
        return sb.toString();
    }

    static String renderSignature(CodeSandbox.ToolSpec tool, int maxSchemaChars) {
        return renderSignature(tool, toJsIdentifier(tool.name()), maxSchemaChars);
    }

    private static String renderSignature(CodeSandbox.ToolSpec tool, String ident, int maxSchemaChars) {
        int cap = maxSchemaChars <= 0 ? DEFAULT_MAX_SCHEMA_CHARS : maxSchemaChars;
        String inputType = renderSchema(tool.parameters(), cap);
        boolean optionalArgs = isEmptyOrAllOptionalObject(tool.parameters());
        return ident + "(args" + (optionalArgs ? "?: " : ": ") + inputType + "): Promise<string>;";
    }

    static String renderSchema(Schema schema, int maxChars) {
        if (schema == null) return "Record<string, unknown>";
        String rendered = renderNode(schema.toMap(), 0);
        if (rendered.length() > maxChars) return "Record<string, unknown>";
        return rendered;
    }

    @SuppressWarnings("unchecked")
    private static boolean isEmptyOrAllOptionalObject(Schema schema) {
        if (schema == null) return true;
        Map<String, Object> map = schema.toMap();
        Object required = map.get("required");
        if (required instanceof List<?> list && !list.isEmpty()) return false;
        return "object".equals(map.get("type")) || !map.containsKey("type");
    }

    @SuppressWarnings("unchecked")
    private static String renderNode(Map<String, Object> node, int depth) {
        if (node == null || node.isEmpty() || depth > MAX_DEPTH) return "unknown";

        if (node.get("enum") instanceof List<?> values && !values.isEmpty()) {
            List<String> parts = new ArrayList<>(values.size());
            for (Object v : values) parts.add(JsonCodec.write(v));
            return String.join(" | ", parts);
        }
        if (node.containsKey("const")) {
            return JsonCodec.write(node.get("const"));
        }
        if (node.get("anyOf") instanceof List<?> branches && !branches.isEmpty()) {
            return renderUnion(branches, depth);
        }
        if (node.get("oneOf") instanceof List<?> branches && !branches.isEmpty()) {
            return renderUnion(branches, depth);
        }

        Object rawType = node.get("type");
        if (rawType instanceof List<?> typeList && !typeList.isEmpty()) {
            List<String> parts = new ArrayList<>(typeList.size());
            for (Object t : typeList) parts.add(renderPrimitiveType(String.valueOf(t), node, depth));
            return String.join(" | ", parts);
        }
        if (rawType instanceof String type) {
            return renderPrimitiveType(type, node, depth);
        }
        if (node.containsKey("properties")) {
            return renderObject(node, depth);
        }
        if (node.containsKey("items")) {
            return renderArray(node, depth);
        }
        return "unknown";
    }

    @SuppressWarnings("unchecked")
    private static String renderUnion(List<?> branches, int depth) {
        Set<String> parts = new LinkedHashSet<>();
        for (Object branch : branches) {
            if (branch instanceof Map<?, ?> m) {
                parts.add(renderNode((Map<String, Object>) m, depth + 1));
            }
        }
        return parts.isEmpty() ? "unknown" : String.join(" | ", parts);
    }

    private static String renderPrimitiveType(String type, Map<String, Object> node, int depth) {
        return switch (type) {
            case "string" -> "string";
            case "integer", "number" -> "number";
            case "boolean" -> "boolean";
            case "null" -> "null";
            case "array" -> renderArray(node, depth);
            case "object" -> renderObject(node, depth);
            default -> "unknown";
        };
    }

    @SuppressWarnings("unchecked")
    private static String renderArray(Map<String, Object> node, int depth) {
        Object items = node.get("items");
        if (items instanceof Map<?, ?> itemMap) {
            String elem = renderNode((Map<String, Object>) itemMap, depth + 1);
            return elem.contains(" | ") ? "(" + elem + ")[]" : elem + "[]";
        }
        return "unknown[]";
    }

    @SuppressWarnings("unchecked")
    private static String renderObject(Map<String, Object> node, int depth) {
        Object rawProps = node.get("properties");
        if (!(rawProps instanceof Map<?, ?> propsMap) || propsMap.isEmpty()) {
            Object addl = node.get("additionalProperties");
            if (addl instanceof Map<?, ?> addlMap) {
                return "Record<string, " + renderNode((Map<String, Object>) addlMap, depth + 1) + ">";
            }
            return "Record<string, unknown>";
        }
        Set<String> required = new LinkedHashSet<>();
        if (node.get("required") instanceof List<?> reqList) {
            for (Object r : reqList) required.add(String.valueOf(r));
        }
        List<String> fields = new ArrayList<>(propsMap.size());
        for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String propName = JS_IDENT.matcher(key).matches() ? key : JsonCodec.write(key);
            String opt = required.contains(key) ? "" : "?";
            String valueType = entry.getValue() instanceof Map<?, ?> vm
                    ? renderNode((Map<String, Object>) vm, depth + 1)
                    : "unknown";
            fields.add(propName + opt + ": " + valueType);
        }
        return "{ " + String.join("; ", fields) + " }";
    }

    private static String sanitizeSingleLine(String text) {
        if (text == null || text.isBlank()) return "";
        return text.replaceAll("\\s+", " ").trim();
    }
}
