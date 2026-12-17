package io.github.bubbletea007.ji.middleware;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;

/**
 * Immutable Agent Skill definition conforming to the {@code agentskills.io} specification.
 *
 * <p>Follows 3-tier progressive disclosure: lightweight {@link Metadata} (Tier 1) is available
 * immediately at discovery time, while full Markdown instructions (Tier 2) and bundled supporting
 * resources such as {@code references/}, {@code assets/}, and {@code scripts/} (Tier 3) are loaded
 * lazily through {@link ContentLoader}.
 */
public final class Skill {

    /** Lightweight Tier 1 discovery metadata parsed from {@code SKILL.md} YAML frontmatter. */
    public record Metadata(
            String name,
            String description,
            String license,
            String compatibility,
            Map<String, String> properties,
            List<String> allowedTools,
            boolean disableModelInvocation,
            String location,
            String baseDir) {

        public Metadata {
            name = Objects.requireNonNull(name, "name").trim();
            description = Objects.requireNonNull(description, "description").trim();
            if (name.isEmpty()) throw new IllegalArgumentException("Skill name must not be blank");
            if (description.isEmpty()) throw new IllegalArgumentException("Skill description must not be blank");
            license = license == null ? "" : license.trim();
            compatibility = compatibility == null ? "" : compatibility.trim();
            properties = (properties == null || properties.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
            allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
            location = location == null ? "" : location.trim();
            baseDir = baseDir == null ? "" : baseDir.trim();
        }
    }

    /** Metadata describing a bundled supporting resource inside a skill ({@code sizeBytes < 0} if unknown). */
    public record Resource(String path, long sizeBytes) {
        public Resource {
            path = SkillFrontmatter.normalizeResourcePath(path);
        }
    }

    /** Non-fatal warning or error collected during skill discovery, parsing, or validation. */
    public record Diagnostic(Severity severity, Kind kind, String skillName, String source, String message) {
        public enum Severity {
            WARNING,
            ERROR
        }

        public enum Kind {
            VALIDATION,
            PARSE,
            IO,
            COLLISION
        }

        public Diagnostic {
            severity = Objects.requireNonNull(severity, "severity");
            kind = Objects.requireNonNull(kind, "kind");
            skillName = skillName == null ? "" : skillName;
            source = source == null ? "" : source;
            message = Objects.requireNonNull(message, "message");
        }
    }

    /** Result of loading skills from a {@link Source}. */
    public record LoadResult(List<Skill> skills, List<Diagnostic> diagnostics) {
        public static final LoadResult EMPTY = new LoadResult(List.of(), List.of());

        public LoadResult {
            skills = skills == null ? List.of() : List.copyOf(skills);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        public static LoadResult of(Skill... skills) {
            return new LoadResult(skills == null ? List.of() : List.of(skills), List.of());
        }

        public static LoadResult of(List<Skill> skills, List<Diagnostic> diagnostics) {
            return new LoadResult(skills, diagnostics);
        }
    }

    /** Result of parsing a single {@code SKILL.md} document. */
    public record ParseResult(Optional<Skill> skill, List<Diagnostic> diagnostics) {
        public ParseResult {
            skill = skill == null ? Optional.empty() : skill;
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    /** Pluggable discovery backend (filesystem, classpath, Spring resources, DB, S3, or custom). */
    @FunctionalInterface
    public interface Source {
        LoadResult load();
    }

    /** Lazy Tier 2 (instructions) and Tier 3 (bundled resources) content loader. */
    public interface ContentLoader {
        String loadBody(CancellationToken cancel) throws Exception;

        default boolean supportsResources() {
            return false;
        }

        default List<Resource> listResources(CancellationToken cancel) throws Exception {
            return List.of();
        }

        default Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws Exception {
            return Optional.empty();
        }
    }

    private final Metadata metadata;
    private final ContentLoader loader;

    private Skill(Metadata metadata, ContentLoader loader) {
        this.metadata = Objects.requireNonNull(metadata, "metadata");
        this.loader = Objects.requireNonNull(loader, "loader");
    }

    /** Creates an in-memory skill with inline Markdown instructions. */
    public static Skill of(String name, String description, String body) {
        return builder(name, description).body(body).build();
    }

    public static Builder builder(String name, String description) {
        return new Builder(name, description);
    }

    /** Parses a {@code SKILL.md} document containing YAML frontmatter and Markdown instructions. */
    public static ParseResult parse(String markdown) {
        return parse(markdown, null, null, null, null);
    }

    /** Parses a {@code SKILL.md} document with optional fallback name and display location. */
    public static ParseResult parse(String markdown, String fallbackName, String location) {
        return parse(markdown, fallbackName, null, location, null);
    }

    /**
     * Parses a {@code SKILL.md} document with full directory/location context used by external
     * {@link Source} implementations.
     */
    public static ParseResult parse(
            String markdown, String fallbackName, String expectedDirName, String location, String baseDir) {
        SkillFrontmatter.Parsed parsed =
                SkillFrontmatter.parse(markdown, fallbackName, expectedDirName, location, baseDir);
        if (!parsed.validToLoad() || parsed.metadata() == null) {
            return new ParseResult(Optional.empty(), parsed.diagnostics());
        }
        Skill skill = new Skill(parsed.metadata(), new InMemoryContentLoader(parsed.body(), Map.of()));
        return new ParseResult(Optional.of(skill), parsed.diagnostics());
    }

    /** Strips YAML frontmatter from a raw {@code SKILL.md} string and returns the trimmed Markdown body. */
    public static String stripFrontmatter(String markdown) {
        return SkillFrontmatter.extract(markdown).body();
    }

    /**
     * Validates and normalizes a skill-relative POSIX resource path (e.g. {@code references/guide.md}),
     * rejecting traversal ({@code ..}), absolute paths, backslashes, drive prefixes, and NUL bytes.
     */
    public static String normalizeResourcePath(String relativePath) {
        return SkillFrontmatter.normalizeResourcePath(relativePath);
    }

    /** Decodes UTF-8 text resource bytes, throwing {@link JiException} if binary (NUL byte detected). */
    public static String decodeTextResource(byte[] bytes, String resourcePath) {
        Objects.requireNonNull(bytes, "bytes");
        if (SkillFrontmatter.looksBinary(bytes)) {
            throw new JiException(
                    JiException.Code.TOOL,
                    "Skill resource appears to be binary and cannot be read as UTF-8 text: " + resourcePath);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public Metadata metadata() {
        return metadata;
    }

    public String name() {
        return metadata.name();
    }

    public String description() {
        return metadata.description();
    }

    public String license() {
        return metadata.license();
    }

    public String compatibility() {
        return metadata.compatibility();
    }

    public Map<String, String> properties() {
        return metadata.properties();
    }

    public List<String> allowedTools() {
        return metadata.allowedTools();
    }

    public boolean disableModelInvocation() {
        return metadata.disableModelInvocation();
    }

    public String location() {
        return metadata.location();
    }

    public String baseDir() {
        return metadata.baseDir();
    }

    public boolean supportsResources() {
        return loader.supportsResources();
    }

    /** Loads the Tier 2 Markdown instructions for this skill. */
    public String loadBody() {
        return loadBody(CancellationToken.none());
    }

    /** Loads the Tier 2 Markdown instructions for this skill, observing {@code cancel}. */
    public String loadBody(CancellationToken cancel) {
        CancellationToken effective = cancel == null ? CancellationToken.none() : cancel;
        effective.throwIfCancelled();
        try {
            String body = loader.loadBody(effective);
            return body == null ? "" : body;
        } catch (JiException e) {
            throw e;
        } catch (Exception e) {
            throw new JiException(JiException.Code.TOOL, "Failed to load skill '" + name() + "': " + e.getMessage(), e);
        }
    }

    /** Lists Tier 3 bundled resources inside this skill. */
    public List<Resource> listResources() {
        return listResources(CancellationToken.none());
    }

    /** Lists Tier 3 bundled resources inside this skill, observing {@code cancel}. */
    public List<Resource> listResources(CancellationToken cancel) {
        CancellationToken effective = cancel == null ? CancellationToken.none() : cancel;
        effective.throwIfCancelled();
        if (!loader.supportsResources()) return List.of();
        try {
            List<Resource> resources = loader.listResources(effective);
            return resources == null ? List.of() : List.copyOf(resources);
        } catch (JiException e) {
            throw e;
        } catch (Exception e) {
            throw new JiException(
                    JiException.Code.TOOL, "Failed to list resources for skill '" + name() + "': " + e.getMessage(), e);
        }
    }

    /** Reads a single Tier 3 text resource relative to this skill root, bounded by {@code maxBytes}. */
    public Optional<String> readResource(String relativePath, long maxBytes) {
        return readResource(relativePath, maxBytes, CancellationToken.none());
    }

    /** Reads a single Tier 3 text resource relative to this skill root, bounded by {@code maxBytes}. */
    public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel) {
        CancellationToken effective = cancel == null ? CancellationToken.none() : cancel;
        effective.throwIfCancelled();
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be >= 1");
        String normalized = normalizeResourcePath(relativePath);
        if (!loader.supportsResources()) return Optional.empty();
        try {
            Optional<String> content = loader.readResource(normalized, maxBytes, effective);
            return content == null ? Optional.empty() : content;
        } catch (JiException e) {
            throw e;
        } catch (Exception e) {
            throw new JiException(
                    JiException.Code.TOOL,
                    "Failed to read resource '" + normalized + "' for skill '" + name() + "': " + e.getMessage(),
                    e);
        }
    }

    /** Returns a copy of this skill backed by a custom {@link ContentLoader}. */
    public Skill withContentLoader(ContentLoader nextLoader) {
        return new Skill(metadata, Objects.requireNonNull(nextLoader, "loader"));
    }

    /** Returns a copy of this skill with updated location/baseDir metadata. */
    public Skill withLocations(String location, String baseDir) {
        Metadata updated = new Metadata(
                metadata.name(),
                metadata.description(),
                metadata.license(),
                metadata.compatibility(),
                metadata.properties(),
                metadata.allowedTools(),
                metadata.disableModelInvocation(),
                location,
                baseDir);
        return new Skill(updated, loader);
    }

    @Override
    public String toString() {
        return "Skill[name=" + metadata.name() + ", location=" + metadata.location() + ", disableModelInvocation="
                + metadata.disableModelInvocation() + "]";
    }

    public static final class Builder {
        private final String name;
        private final String description;
        private String license = "";
        private String compatibility = "";
        private final Map<String, String> properties = new LinkedHashMap<>();
        private final List<String> allowedTools = new ArrayList<>();
        private boolean disableModelInvocation;
        private String location = "";
        private String baseDir = "";
        private String body = "";
        private final Map<String, String> resources = new LinkedHashMap<>();
        private ContentLoader loader;

        private Builder(String name, String description) {
            this.name = Objects.requireNonNull(name, "name");
            this.description = Objects.requireNonNull(description, "description");
        }

        public Builder license(String value) {
            this.license = value == null ? "" : value;
            return this;
        }

        public Builder compatibility(String value) {
            this.compatibility = value == null ? "" : value;
            return this;
        }

        public Builder property(String key, String value) {
            if (key != null && !key.isBlank() && value != null) properties.put(key.trim(), value);
            return this;
        }

        public Builder properties(Map<String, String> values) {
            if (values != null) values.forEach(this::property);
            return this;
        }

        public Builder allowedTools(String... tools) {
            if (tools != null) {
                for (String t : tools) {
                    if (t != null && !t.isBlank()) allowedTools.add(t.trim());
                }
            }
            return this;
        }

        public Builder allowedTools(Collection<String> tools) {
            if (tools != null) {
                for (String t : tools) {
                    if (t != null && !t.isBlank()) allowedTools.add(t.trim());
                }
            }
            return this;
        }

        public Builder disableModelInvocation(boolean value) {
            this.disableModelInvocation = value;
            return this;
        }

        public Builder location(String value) {
            this.location = value == null ? "" : value;
            return this;
        }

        public Builder baseDir(String value) {
            this.baseDir = value == null ? "" : value;
            return this;
        }

        public Builder body(String value) {
            this.body = value == null ? "" : value;
            return this;
        }

        public Builder resource(String relativePath, String content) {
            String normalized = normalizeResourcePath(relativePath);
            resources.put(normalized, Objects.requireNonNull(content, "content"));
            return this;
        }

        public Builder resources(Map<String, String> extra) {
            if (extra != null) extra.forEach(this::resource);
            return this;
        }

        public Builder contentLoader(ContentLoader customLoader) {
            this.loader = Objects.requireNonNull(customLoader, "loader");
            return this;
        }

        public Skill build() {
            Metadata meta = new Metadata(
                    name,
                    description,
                    license,
                    compatibility,
                    properties,
                    allowedTools,
                    disableModelInvocation,
                    location,
                    baseDir);
            ContentLoader effectiveLoader =
                    loader != null ? loader : new InMemoryContentLoader(body, Map.copyOf(resources));
            return new Skill(meta, effectiveLoader);
        }
    }

    private static final class InMemoryContentLoader implements ContentLoader {
        private final String body;
        private final Map<String, String> resources;

        InMemoryContentLoader(String body, Map<String, String> resources) {
            this.body = body == null ? "" : body;
            this.resources = resources == null ? Map.of() : resources;
        }

        @Override
        public String loadBody(CancellationToken cancel) {
            return body;
        }

        @Override
        public boolean supportsResources() {
            return !resources.isEmpty();
        }

        @Override
        public List<Resource> listResources(CancellationToken cancel) {
            if (resources.isEmpty()) return List.of();
            List<Resource> out = new ArrayList<>(resources.size());
            resources.forEach(
                    (path, content) -> out.add(new Resource(path, content.getBytes(StandardCharsets.UTF_8).length)));
            return List.copyOf(out);
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel) {
            String content = resources.get(relativePath);
            if (content == null) return Optional.empty();
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maxBytes) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + relativePath + "' exceeds max size (" + bytes.length + " > " + maxBytes
                                + " bytes)");
            }
            return Optional.of(content);
        }
    }
}
