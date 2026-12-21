package io.github.bubbletea007.ji.skills;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

/**
 * Package-private Agent Skills ({@code SKILL.md}) YAML 1.2 frontmatter parser (powered by
 * {@code snakeyaml-engine}), spec validator, resource path normalizer, and XML escaper.
 */
final class SkillFrontmatter {
    static final int MAX_NAME_LENGTH = 64;
    static final int MAX_DESCRIPTION_LENGTH = 1024;
    static final int MAX_COMPATIBILITY_LENGTH = 500;
    private static final int MAX_YAML_CODE_POINTS = 512 * 1024;

    private static final LoadSettings YAML_SETTINGS = LoadSettings.builder()
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_YAML_CODE_POINTS)
            .build();

    record Extracted(boolean hasFrontmatter, boolean unclosed, String yaml, String body) {}

    record Parsed(Skill.Metadata metadata, String body, boolean validToLoad, List<Skill.Diagnostic> diagnostics) {}

    private SkillFrontmatter() {}

    static Extracted extract(String raw) {
        if (raw == null || raw.isEmpty()) return new Extracted(false, false, "", "");
        String text = raw.charAt(0) == '\uFEFF' ? raw.substring(1) : raw;
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        int firstNl = text.indexOf('\n');
        String firstLine = firstNl < 0 ? text : text.substring(0, firstNl);
        if (!firstLine.equals("---") && !firstLine.trim().equals("---")) {
            return new Extracted(false, false, "", text.trim());
        }
        if (firstNl < 0) return new Extracted(true, true, "", "");
        int pos = firstNl + 1;
        while (pos <= text.length()) {
            int nextNl = text.indexOf('\n', pos);
            int lineEnd = nextNl < 0 ? text.length() : nextNl;
            String line = text.substring(pos, lineEnd);
            // Closing document marker must start at column 0 (never match indented block-scalar text).
            if (isClosingMarker(line)) {
                String yaml = text.substring(firstNl + 1, pos);
                String body = nextNl < 0 ? "" : text.substring(nextNl + 1).trim();
                return new Extracted(true, false, yaml, body);
            }
            if (nextNl < 0) break;
            pos = nextNl + 1;
        }
        return new Extracted(true, true, "", "");
    }

    private static boolean isClosingMarker(String line) {
        if (line.length() < 3) return false;
        if (!(line.startsWith("---") || line.startsWith("..."))) return false;
        for (int i = 3; i < line.length(); i++) {
            if (!Character.isWhitespace(line.charAt(i))) return false;
        }
        return true;
    }

    static Parsed parse(String markdown, String fallbackName, String expectedDirName, String location, String baseDir) {
        String source = (location != null && !location.isBlank()) ? location : "<inline>";
        Extracted ext = extract(markdown);
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        if (ext.unclosed()) {
            diagnostics.add(Skill.Diagnostic.error(
                    fallbackName == null ? "" : fallbackName,
                    source,
                    "Unclosed YAML frontmatter (missing closing '---')"));
            return new Parsed(null, "", false, List.copyOf(diagnostics));
        }

        Map<?, ?> root = Map.of();
        if (ext.hasFrontmatter() && !ext.yaml().isBlank()) {
            try {
                Object loaded = new Load(YAML_SETTINGS).loadFromString(ext.yaml());
                if (loaded instanceof Map<?, ?> map) {
                    root = map;
                } else if (loaded != null) {
                    diagnostics.add(Skill.Diagnostic.error(
                            fallbackName == null ? "" : fallbackName, source, "YAML frontmatter must be a mapping"));
                    return new Parsed(null, ext.body(), false, List.copyOf(diagnostics));
                }
            } catch (YamlEngineException e) {
                diagnostics.add(Skill.Diagnostic.error(
                        fallbackName == null ? "" : fallbackName,
                        source,
                        "Invalid YAML frontmatter: " + e.getMessage()));
                return new Parsed(null, ext.body(), false, List.copyOf(diagnostics));
            }
        }

        String rawName = scalarString(root.get("name"));
        String name = !rawName.isEmpty() ? rawName : (fallbackName != null ? fallbackName.trim() : "");
        String description = scalarString(root.get("description"));
        String license = scalarString(root.get("license"));
        String compatibility = scalarString(root.get("compatibility"));

        boolean disableModelInvocation = false;
        Object rawDisable = root.get("disable-model-invocation");
        if (rawDisable instanceof Boolean b) {
            disableModelInvocation = b;
        } else if (rawDisable != null) {
            String lower = String.valueOf(rawDisable).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(lower)) {
                disableModelInvocation = true;
            } else if (!"false".equals(lower) && !lower.isEmpty()) {
                diagnostics.add(Skill.Diagnostic.warning(
                        name, source, "disable-model-invocation must be a boolean (true/false), got: " + rawDisable));
            }
        }

        Map<String, String> properties = new LinkedHashMap<>();
        Object rawMeta = root.get("metadata");
        if (rawMeta instanceof Map<?, ?> metaMap) {
            metaMap.forEach((k, v) -> {
                if (k != null && v != null) {
                    String key = String.valueOf(k).trim();
                    if (!key.isEmpty()) properties.put(key, String.valueOf(v).trim());
                }
            });
        } else if (rawMeta != null) {
            diagnostics.add(Skill.Diagnostic.warning(name, source, "metadata must be a key-value mapping"));
        }

        List<String> allowedTools = parseAllowedTools(root.get("allowed-tools"));

        boolean validToLoad = true;
        if (name.isEmpty()) {
            diagnostics.add(Skill.Diagnostic.error("", source, "name is required"));
            validToLoad = false;
        } else {
            validateName(name, expectedDirName, source, diagnostics);
        }

        if (description.isEmpty()) {
            diagnostics.add(Skill.Diagnostic.error(name, source, "description is required"));
            validToLoad = false;
        } else if (description.length() > MAX_DESCRIPTION_LENGTH) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name,
                    source,
                    "description exceeds " + MAX_DESCRIPTION_LENGTH + " characters (" + description.length() + ")"));
        }

        if (compatibility.length() > MAX_COMPATIBILITY_LENGTH) {
            diagnostics.add(Skill.Diagnostic.warning(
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
            diagnostics.add(Skill.Diagnostic.warning(
                    metadata.name(),
                    source,
                    "description exceeds " + MAX_DESCRIPTION_LENGTH + " characters ("
                            + metadata.description().length() + ")"));
        }
        if (metadata.compatibility().length() > MAX_COMPATIBILITY_LENGTH) {
            diagnostics.add(Skill.Diagnostic.warning(
                    metadata.name(),
                    source,
                    "compatibility exceeds " + MAX_COMPATIBILITY_LENGTH + " characters ("
                            + metadata.compatibility().length() + ")"));
        }
        return List.copyOf(diagnostics);
    }

    private static List<String> parseAllowedTools(Object raw) {
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } else {
            for (String token : String.valueOf(raw).trim().split("[,\\s]+")) {
                if (!token.isBlank()) out.add(token.trim());
            }
        }
        return out;
    }

    private static String scalarString(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static void validateName(
            String name, String expectedDirName, String source, List<Skill.Diagnostic> diagnostics) {
        if (name.length() > MAX_NAME_LENGTH) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name, source, "name exceeds " + MAX_NAME_LENGTH + " characters (" + name.length() + ")"));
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
            diagnostics.add(Skill.Diagnostic.warning(
                    name, source, "name contains invalid characters (must be lowercase a-z, 0-9, and hyphens only)"));
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            diagnostics.add(Skill.Diagnostic.warning(name, source, "name must not start or end with a hyphen"));
        }
        if (name.contains("--")) {
            diagnostics.add(Skill.Diagnostic.warning(name, source, "name must not contain consecutive hyphens"));
        }
        if (expectedDirName != null && !expectedDirName.isBlank() && !name.equals(expectedDirName)) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name, source, "name '" + name + "' does not match parent directory '" + expectedDirName + "'"));
        }
    }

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
