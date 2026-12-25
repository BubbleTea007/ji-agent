package io.github.bubbletea007.ji.skills;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    static final Set<String> SKIPPED_DIRS = Set.of(".git", ".ji", "node_modules", "target", "build");
    private static final Set<String> KNOWN_FRONTMATTER_FIELDS = Set.of(
            "name", "description", "license", "compatibility", "metadata", "allowed-tools", "disable-model-invocation");
    private static final int MAX_YAML_CODE_POINTS = 512 * 1024;

    private static final LoadSettings YAML_SETTINGS = LoadSettings.builder()
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_YAML_CODE_POINTS)
            .build();

    record Extracted(boolean hasFrontmatter, boolean unclosed, String yaml, String body) {}

    private SkillFrontmatter() {}

    static Extracted extract(String raw) {
        if (raw == null || raw.isEmpty()) return new Extracted(false, false, "", "");
        String text = raw.charAt(0) == '\uFEFF' ? raw.substring(1) : raw;
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        int firstNl = text.indexOf('\n');
        String firstLine = firstNl < 0 ? text : text.substring(0, firstNl);
        if (!isFenceMarker(firstLine, "---")) {
            return new Extracted(false, false, "", text.trim());
        }
        if (firstNl < 0) return new Extracted(true, true, "", "");
        int pos = firstNl + 1;
        while (pos <= text.length()) {
            int nextNl = text.indexOf('\n', pos);
            int lineEnd = nextNl < 0 ? text.length() : nextNl;
            String line = text.substring(pos, lineEnd);
            // Closing document marker must start at column 0 (never match indented block-scalar text).
            if (isFenceMarker(line, "---") || isFenceMarker(line, "...")) {
                String yaml = text.substring(firstNl + 1, pos);
                String body = nextNl < 0 ? "" : text.substring(nextNl + 1).trim();
                return new Extracted(true, false, yaml, body);
            }
            if (nextNl < 0) break;
            pos = nextNl + 1;
        }
        return new Extracted(true, true, "", "");
    }

    private static boolean isFenceMarker(String line, String marker) {
        if (line.length() < marker.length() || !line.startsWith(marker)) return false;
        for (int i = marker.length(); i < line.length(); i++) {
            if (!Character.isWhitespace(line.charAt(i))) return false;
        }
        return true;
    }

    static Skill.ParseResult parse(
            String markdown,
            String fallbackName,
            String expectedDirName,
            String location,
            String baseDir,
            Skill.ContentLoader loaderOverride) {
        String source = (location != null && !location.isBlank()) ? location : "<inline>";
        Extracted ext = extract(markdown);
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        if (ext.unclosed()) {
            diagnostics.add(Skill.Diagnostic.error(
                    fallbackName == null ? "" : fallbackName,
                    source,
                    "Unclosed YAML frontmatter (missing closing '---')"));
            return new Skill.ParseResult(Optional.empty(), List.copyOf(diagnostics));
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
                    return new Skill.ParseResult(Optional.empty(), List.copyOf(diagnostics));
                }
            } catch (YamlEngineException e) {
                diagnostics.add(Skill.Diagnostic.error(
                        fallbackName == null ? "" : fallbackName,
                        source,
                        "Invalid YAML frontmatter: " + e.getMessage()));
                return new Skill.ParseResult(Optional.empty(), List.copyOf(diagnostics));
            }
        }

        String rawName = scalarString(root.get("name"), "name", source, diagnostics);
        String name = !rawName.isEmpty() ? rawName : (fallbackName != null ? fallbackName.trim() : "");
        if (rawName.isEmpty() && !name.isEmpty()) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name,
                    source,
                    "name is required in YAML frontmatter (falling back to directory name '" + name + "')"));
        }
        for (Object keyObj : root.keySet()) {
            if (keyObj == null) continue;
            String key = String.valueOf(keyObj);
            if (!KNOWN_FRONTMATTER_FIELDS.contains(key)) {
                diagnostics.add(Skill.Diagnostic.warning(
                        name,
                        source,
                        "Unknown top-level frontmatter field '" + key
                                + "' (store custom properties under 'metadata')"));
            }
        }
        String description = scalarString(root.get("description"), "description", source, diagnostics);
        String license = scalarString(root.get("license"), "license", source, diagnostics);
        String compatibility = scalarString(root.get("compatibility"), "compatibility", source, diagnostics);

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
        }
        if (description.isEmpty()) {
            diagnostics.add(Skill.Diagnostic.error(name, source, "description is required"));
            validToLoad = false;
        }
        if (!validToLoad) {
            return new Skill.ParseResult(Optional.empty(), List.copyOf(diagnostics));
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
        diagnostics.addAll(validateMetadata(metadata, expectedDirName));
        Skill.ContentLoader loader =
                loaderOverride != null ? loaderOverride : new Skill.InMemoryContentLoader(ext.body(), Map.of());
        return new Skill.ParseResult(Optional.of(new Skill(metadata, loader)), List.copyOf(diagnostics));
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
            return out;
        }
        // Parenthesis-aware split so patterns like "Bash(git status) Read" stay intact.
        String s = String.valueOf(raw).trim();
        StringBuilder current = new StringBuilder();
        int parenDepth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                parenDepth++;
                current.append(c);
            } else if (c == ')') {
                if (parenDepth > 0) parenDepth--;
                current.append(c);
            } else if (parenDepth == 0 && (c == ',' || Character.isWhitespace(c))) {
                if (!current.isEmpty()) {
                    out.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) out.add(current.toString());
        return out;
    }

    private static String scalarString(Object value, String field, String source, List<Skill.Diagnostic> diagnostics) {
        if (value == null) return "";
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            diagnostics.add(Skill.Diagnostic.error("", source, field + " must be a scalar value"));
            return "";
        }
        return String.valueOf(value).trim();
    }

    private static void validateName(
            String name, String expectedDirName, String source, List<Skill.Diagnostic> diagnostics) {
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC);
        int codePoints = normalized.codePointCount(0, normalized.length());
        if (codePoints > MAX_NAME_LENGTH) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name, source, "name exceeds " + MAX_NAME_LENGTH + " characters (" + codePoints + ")"));
        }
        boolean invalidChar = false;
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            boolean validCp = cp == '-'
                    || Character.isDigit(cp)
                    || (Character.isLetter(cp) && !Character.isUpperCase(cp) && !Character.isTitleCase(cp));
            if (!validCp) {
                invalidChar = true;
                break;
            }
            i += Character.charCount(cp);
        }
        if (invalidChar) {
            diagnostics.add(Skill.Diagnostic.warning(
                    name,
                    source,
                    "name contains invalid characters (must be lowercase Unicode alphanumeric and hyphens only)"));
        }
        if (normalized.startsWith("-") || normalized.endsWith("-")) {
            diagnostics.add(Skill.Diagnostic.warning(name, source, "name must not start or end with a hyphen"));
        }
        if (normalized.contains("--")) {
            diagnostics.add(Skill.Diagnostic.warning(name, source, "name must not contain consecutive hyphens"));
        }
        if (expectedDirName != null
                && !expectedDirName.isBlank()
                && !normalized.equals(Normalizer.normalize(expectedDirName, Normalizer.Form.NFKC))) {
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
            if (part.isEmpty()
                    || ".".equals(part)
                    || "..".equals(part)
                    || part.startsWith(".")
                    || SKIPPED_DIRS.contains(part)) {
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
