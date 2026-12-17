package io.github.bubbletea007.ji.middleware;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private zero-dependency Agent Skills ({@code SKILL.md}) YAML frontmatter parser,
 * spec validator, resource path normalizer, and XML escaper.
 */
final class SkillFrontmatter {
    static final int MAX_NAME_LENGTH = 64;
    static final int MAX_DESCRIPTION_LENGTH = 1024;
    static final int MAX_COMPATIBILITY_LENGTH = 500;

    record Extracted(boolean hasFrontmatter, boolean unclosed, String yaml, String body) {}

    record Parsed(Skill.Metadata metadata, String body, boolean validToLoad, List<Skill.Diagnostic> diagnostics) {}

    private SkillFrontmatter() {}

    static Extracted extract(String raw) {
        if (raw == null || raw.isEmpty()) return new Extracted(false, false, "", "");
        String text = raw.charAt(0) == '\uFEFF' ? raw.substring(1) : raw;
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        int firstNl = text.indexOf('\n');
        String firstLine = firstNl < 0 ? text : text.substring(0, firstNl);
        if (!firstLine.trim().equals("---")) {
            return new Extracted(false, false, "", text.trim());
        }
        if (firstNl < 0) {
            return new Extracted(true, true, "", "");
        }
        int pos = firstNl + 1;
        while (pos <= text.length()) {
            int nextNl = text.indexOf('\n', pos);
            int lineEnd = nextNl < 0 ? text.length() : nextNl;
            String line = text.substring(pos, lineEnd);
            String trimmed = line.trim();
            if (trimmed.equals("---") || trimmed.equals("...")) {
                String yaml = text.substring(firstNl + 1, pos);
                String body = nextNl < 0 ? "" : text.substring(nextNl + 1).trim();
                return new Extracted(true, false, yaml, body);
            }
            if (nextNl < 0) break;
            pos = nextNl + 1;
        }
        return new Extracted(true, true, "", "");
    }

    static Parsed parse(String markdown, String fallbackName, String expectedDirName, String location, String baseDir) {
        String source = (location != null && !location.isBlank()) ? location : "<inline>";
        Extracted ext = extract(markdown);
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        if (ext.unclosed()) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.PARSE,
                    fallbackName == null ? "" : fallbackName,
                    source,
                    "Unclosed YAML frontmatter (missing closing '---')"));
            return new Parsed(null, "", false, List.copyOf(diagnostics));
        }

        Map<String, String> scalars = new LinkedHashMap<>();
        Map<String, String> properties = new LinkedHashMap<>();
        List<String> allowedTools = new ArrayList<>();
        if (ext.hasFrontmatter()) {
            parseYamlBlock(ext.yaml(), source, fallbackName, scalars, properties, allowedTools, diagnostics);
        }

        String rawName = scalars.get("name");
        String name = (rawName != null && !rawName.isBlank())
                ? rawName.trim()
                : (fallbackName != null ? fallbackName.trim() : "");
        String description = scalars.getOrDefault("description", "").trim();
        String license = scalars.getOrDefault("license", "").trim();
        String compatibility = scalars.getOrDefault("compatibility", "").trim();

        boolean disableModelInvocation = false;
        String disableRaw = scalars.get("disable-model-invocation");
        if (disableRaw != null && !disableRaw.isBlank()) {
            String lower = disableRaw.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(lower)) {
                disableModelInvocation = true;
            } else if (!"false".equals(lower)) {
                diagnostics.add(new Skill.Diagnostic(
                        Skill.Diagnostic.Severity.WARNING,
                        Skill.Diagnostic.Kind.VALIDATION,
                        name,
                        source,
                        "disable-model-invocation must be a boolean (true/false), got: " + disableRaw));
            }
        }

        boolean validToLoad = true;
        if (name.isEmpty()) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR, Skill.Diagnostic.Kind.VALIDATION, "", source, "name is required"));
            validToLoad = false;
        } else {
            validateName(name, expectedDirName, source, diagnostics);
        }

        if (description.isEmpty()) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "description is required"));
            validToLoad = false;
        } else if (description.length() > MAX_DESCRIPTION_LENGTH) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "description exceeds " + MAX_DESCRIPTION_LENGTH + " characters (" + description.length() + ")"));
        }

        if (compatibility.length() > MAX_COMPATIBILITY_LENGTH) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "compatibility exceeds " + MAX_COMPATIBILITY_LENGTH + " characters (" + compatibility.length()
                            + ")"));
        }

        if (!validToLoad) {
            return new Parsed(null, ext.body(), false, List.copyOf(diagnostics));
        }

        Skill.Metadata metadata = new Skill.Metadata(
                name,
                description,
                license,
                compatibility,
                Collections.unmodifiableMap(properties),
                List.copyOf(allowedTools),
                disableModelInvocation,
                location == null ? "" : location,
                baseDir == null ? "" : baseDir);
        return new Parsed(metadata, ext.body(), true, List.copyOf(diagnostics));
    }

    static List<Skill.Diagnostic> validateMetadata(Skill.Metadata metadata, String expectedDirName) {
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        String source = metadata.location().isEmpty() ? "<inline>" : metadata.location();
        validateName(metadata.name(), expectedDirName, source, diagnostics);
        if (metadata.description().length() > MAX_DESCRIPTION_LENGTH) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    metadata.name(),
                    source,
                    "description exceeds " + MAX_DESCRIPTION_LENGTH + " characters ("
                            + metadata.description().length() + ")"));
        }
        if (metadata.compatibility().length() > MAX_COMPATIBILITY_LENGTH) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    metadata.name(),
                    source,
                    "compatibility exceeds " + MAX_COMPATIBILITY_LENGTH + " characters ("
                            + metadata.compatibility().length() + ")"));
        }
        return List.copyOf(diagnostics);
    }

    private static void validateName(
            String name, String expectedDirName, String source, List<Skill.Diagnostic> diagnostics) {
        if (name.length() > MAX_NAME_LENGTH) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "name exceeds " + MAX_NAME_LENGTH + " characters (" + name.length() + ")"));
        }
        boolean invalidChar = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) {
                invalidChar = true;
                break;
            }
        }
        if (invalidChar) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "name contains invalid characters (must be lowercase a-z, 0-9, and hyphens only)"));
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "name must not start or end with a hyphen"));
        }
        if (name.contains("--")) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "name must not contain consecutive hyphens"));
        }
        if (expectedDirName != null && !expectedDirName.isBlank() && !name.equals(expectedDirName)) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.WARNING,
                    Skill.Diagnostic.Kind.VALIDATION,
                    name,
                    source,
                    "name '" + name + "' does not match parent directory '" + expectedDirName + "'"));
        }
    }

    private static void parseYamlBlock(
            String yaml,
            String source,
            String fallbackName,
            Map<String, String> scalars,
            Map<String, String> properties,
            List<String> allowedTools,
            List<Skill.Diagnostic> diagnostics) {
        String[] lines = yaml.split("\n", -1);
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++;
                continue;
            }
            if (leadingSpaces(line) > 0) {
                i++;
                continue;
            }
            int colon = findMappingColon(line);
            if (colon <= 0) {
                diagnostics.add(new Skill.Diagnostic(
                        Skill.Diagnostic.Severity.WARNING,
                        Skill.Diagnostic.Kind.PARSE,
                        fallbackName == null ? "" : fallbackName,
                        source,
                        "Ignoring malformed frontmatter line: " + trimmed));
                i++;
                continue;
            }
            String key = line.substring(0, colon).trim();
            String rest = line.substring(colon + 1).trim();
            i++;

            if ("metadata".equals(key)) {
                if (rest.startsWith("{") && rest.endsWith("}")) {
                    parseFlowMap(rest.substring(1, rest.length() - 1), properties);
                } else {
                    while (i < lines.length) {
                        String next = lines[i];
                        String nextTrimmed = next.trim();
                        if (nextTrimmed.isEmpty() || nextTrimmed.startsWith("#")) {
                            i++;
                            continue;
                        }
                        if (leadingSpaces(next) == 0) break;
                        int subColon = findMappingColon(next);
                        if (subColon > 0) {
                            String mk = next.substring(0, subColon).trim();
                            String mv = unquoteScalar(stripInlineComment(
                                    next.substring(subColon + 1).trim()));
                            if (!mk.isEmpty()) properties.put(mk, mv);
                        }
                        i++;
                    }
                }
                continue;
            }

            if ("allowed-tools".equals(key)) {
                if (!rest.isEmpty()) {
                    parseToolListInline(stripInlineComment(rest), allowedTools);
                } else {
                    while (i < lines.length) {
                        String next = lines[i];
                        String nextTrimmed = next.trim();
                        if (nextTrimmed.isEmpty() || nextTrimmed.startsWith("#")) {
                            i++;
                            continue;
                        }
                        if (leadingSpaces(next) == 0) break;
                        if (nextTrimmed.startsWith("- ")) {
                            String item = unquoteScalar(
                                    stripInlineComment(nextTrimmed.substring(2).trim()));
                            if (!item.isEmpty()) allowedTools.add(item);
                        }
                        i++;
                    }
                }
                continue;
            }

            BlockHeader block = parseBlockHeader(rest);
            if (block != null) {
                List<String> blockLines = new ArrayList<>();
                while (i < lines.length) {
                    String next = lines[i];
                    if (next.trim().isEmpty()) {
                        blockLines.add("");
                        i++;
                        continue;
                    }
                    if (leadingSpaces(next) == 0) break;
                    blockLines.add(next);
                    i++;
                }
                scalars.put(key, assembleBlockScalar(blockLines, block));
                continue;
            }

            if (rest.isEmpty()) {
                // Skip nested lines for unknown or empty-value top-level keys (e.g. tags:\n  - foo)
                while (i < lines.length) {
                    String next = lines[i];
                    if (next.trim().isEmpty() || leadingSpaces(next) > 0) {
                        i++;
                    } else {
                        break;
                    }
                }
                scalars.put(key, "");
                continue;
            }

            scalars.put(key, unquoteScalar(stripInlineComment(rest)));
        }
    }

    private record BlockHeader(boolean folded, char chomp, int explicitIndent) {}

    private static BlockHeader parseBlockHeader(String value) {
        if (value == null || value.isEmpty()) return null;
        String clean = stripInlineComment(value).trim();
        if (clean.isEmpty()) return null;
        char style = clean.charAt(0);
        if (style != '|' && style != '>') return null;
        boolean folded = style == '>';
        char chomp = ' ';
        int indent = 0;
        for (int idx = 1; idx < clean.length(); idx++) {
            char c = clean.charAt(idx);
            if ((c == '-' || c == '+') && chomp == ' ') {
                chomp = c;
            } else if (c >= '1' && c <= '9' && indent == 0) {
                indent = c - '0';
            } else {
                return null;
            }
        }
        return new BlockHeader(folded, chomp, indent);
    }

    private static String assembleBlockScalar(List<String> rawLines, BlockHeader header) {
        int baseIndent = header.explicitIndent();
        if (baseIndent == 0) {
            for (String l : rawLines) {
                if (!l.trim().isEmpty()) {
                    baseIndent = leadingSpaces(l);
                    break;
                }
            }
        }
        List<String> stripped = new ArrayList<>(rawLines.size());
        for (String l : rawLines) {
            if (l.trim().isEmpty()) {
                stripped.add("");
            } else {
                int cut = Math.min(baseIndent, leadingSpaces(l));
                stripped.add(l.substring(cut));
            }
        }
        int trailingBlanks = 0;
        int end = stripped.size();
        while (end > 0 && stripped.get(end - 1).isEmpty()) {
            trailingBlanks++;
            end--;
        }
        List<String> content = stripped.subList(0, end);
        StringBuilder sb = new StringBuilder();
        if (!header.folded()) {
            for (int idx = 0; idx < content.size(); idx++) {
                if (idx > 0) sb.append('\n');
                sb.append(content.get(idx));
            }
        } else {
            boolean prevWasBlank = false;
            boolean prevWasMoreIndented = false;
            for (int idx = 0; idx < content.size(); idx++) {
                String line = content.get(idx);
                if (line.isEmpty()) {
                    sb.append('\n');
                    prevWasBlank = true;
                    continue;
                }
                boolean moreIndented = leadingSpaces(line) > 0;
                if (idx > 0) {
                    if (prevWasBlank || prevWasMoreIndented || moreIndented) {
                        if (!prevWasBlank) sb.append('\n');
                    } else {
                        sb.append(' ');
                    }
                }
                sb.append(line);
                prevWasBlank = false;
                prevWasMoreIndented = moreIndented;
            }
        }
        if (header.chomp() == '+') {
            if (!content.isEmpty()) sb.append('\n');
            for (int b = 0; b < trailingBlanks; b++) sb.append('\n');
        } else if (header.chomp() == ' ' && !content.isEmpty()) {
            sb.append('\n');
        }
        return sb.toString();
    }

    private static void parseFlowMap(String inner, Map<String, String> out) {
        for (String entry : splitFlowItems(inner)) {
            int colon = findMappingColon(entry);
            if (colon > 0) {
                String k = unquoteScalar(entry.substring(0, colon).trim());
                String v = unquoteScalar(entry.substring(colon + 1).trim());
                if (!k.isEmpty()) out.put(k, v);
            }
        }
    }

    private static void parseToolListInline(String value, List<String> out) {
        String trimmed = value.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            for (String item : splitFlowItems(trimmed.substring(1, trimmed.length() - 1))) {
                String clean = unquoteScalar(item.trim());
                if (!clean.isEmpty()) out.add(clean);
            }
            return;
        }
        String unquoted = unquoteScalar(trimmed);
        for (String token : unquoted.split("[\\s,]+")) {
            if (!token.isBlank()) out.add(token.trim());
        }
    }

    private static List<String> splitFlowItems(String text) {
        List<String> items = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                cur.append(c);
                if (c == '\\' && quote == '"' && i + 1 < text.length()) {
                    cur.append(text.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                cur.append(c);
            } else if (c == ',') {
                items.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) items.add(cur.toString());
        return items;
    }

    private static int findMappingColon(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < line.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == ':') {
                if (i + 1 == line.length() || Character.isWhitespace(line.charAt(i + 1))) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String stripInlineComment(String value) {
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < value.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '#' && i > 0 && Character.isWhitespace(value.charAt(i - 1))) {
                return value.substring(0, i).trim();
            }
        }
        return value;
    }

    private static String unquoteScalar(String v) {
        if (v == null || v.length() < 2) return v == null ? "" : v;
        if (v.startsWith("\"") && v.endsWith("\"")) {
            String inner = v.substring(1, v.length() - 1);
            StringBuilder sb = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char next = inner.charAt(++i);
                    switch (next) {
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        default -> sb.append('\\').append(next);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        if (v.startsWith("'") && v.endsWith("'")) {
            return v.substring(1, v.length() - 1).replace("''", "'");
        }
        return v;
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i;
    }

    /**
     * Normalizes a skill-relative resource path to POSIX form and rejects traversal ({@code ..}),
     * absolute paths, backslashes, drive colons, and NUL bytes.
     */
    static String normalizeResourcePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Resource path must not be blank");
        }
        String trimmed = rawPath.trim();
        if (trimmed.indexOf('\0') >= 0
                || trimmed.indexOf('\\') >= 0
                || trimmed.indexOf(':') >= 0
                || trimmed.startsWith("/")) {
            throw new IllegalArgumentException("Invalid relative resource path: " + rawPath);
        }
        String[] parts = trimmed.split("/", -1);
        List<String> clean = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("Invalid relative resource path: " + rawPath);
            }
            clean.add(part);
        }
        return String.join("/", clean);
    }

    static boolean looksBinary(byte[] bytes) {
        int probe = Math.min(bytes.length, 8192);
        for (int i = 0; i < probe; i++) {
            if (bytes[i] == 0) return true;
        }
        return false;
    }

    static String escapeXml(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
