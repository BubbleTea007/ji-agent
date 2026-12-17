package io.github.bubbletea007.ji.spring;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.middleware.Skill;

/**
 * Package-private {@link Skill.Source} backed by Spring's {@link ResourcePatternResolver},
 * supporting {@code classpath*:}, {@code classpath:}, {@code file:}, and nested Spring Boot
 * executable JARs without importing optional {@code ji-agent} types.
 */
final class SpringSkillSource implements Skill.Source {
    private static final String SKILL_FILE = "SKILL.md";
    private static final long MAX_SKILL_BYTES = 512 * 1024;
    private static final Set<String> SKIPPED_SEGMENTS = Set.of(".git", ".ji", "node_modules", "target", "build");

    private final ResourcePatternResolver resolver;
    private final List<String> locations;

    SpringSkillSource(ResourcePatternResolver resolver, List<String> locations) {
        this.resolver = resolver;
        this.locations = List.copyOf(locations);
    }

    @Override
    public Skill.LoadResult load() {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        List<String> discoveredSkillDirUrls = new ArrayList<>();

        for (String rawLocation : locations) {
            if (rawLocation == null || rawLocation.isBlank()) continue;
            String pattern = toSkillPattern(rawLocation.trim());
            Resource[] matched;
            try {
                matched = resolver.getResources(pattern);
            } catch (IOException e) {
                diagnostics.add(new Skill.Diagnostic(
                        Skill.Diagnostic.Severity.WARNING,
                        Skill.Diagnostic.Kind.IO,
                        "",
                        rawLocation,
                        "Failed to scan skill location '" + rawLocation + "': " + e.getMessage()));
                continue;
            }
            Arrays.sort(matched, Comparator.comparing(SpringSkillSource::safeUrlString));
            for (Resource res : matched) {
                if (!res.exists() || !res.isReadable()) continue;
                String urlStr = safeUrlString(res);
                if (!seenUrls.add(urlStr)) continue;
                if (!urlStr.endsWith("/" + SKILL_FILE) && !urlStr.equals(SKILL_FILE)) continue;

                String skillDirUrl = urlStr.substring(0, urlStr.length() - SKILL_FILE.length());
                if (discoveredSkillDirUrls.stream().anyMatch(skillDirUrl::startsWith)) {
                    continue;
                }
                discoveredSkillDirUrls.add(skillDirUrl);

                byte[] bytes;
                try {
                    bytes = readResourceBounded(res, MAX_SKILL_BYTES);
                } catch (IOException e) {
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.ERROR,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            urlStr,
                            "Failed to read SKILL.md: " + e.getMessage()));
                    continue;
                }
                if (bytes == null) {
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.ERROR,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            urlStr,
                            "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes)"));
                    continue;
                }

                Path localSkillDir = tryResolveRealSkillDir(res);
                String baseDir = localSkillDir != null ? localSkillDir.toString() : "";
                String dirName = extractParentDirName(skillDirUrl);
                String raw = new String(bytes, StandardCharsets.UTF_8);

                Skill.ParseResult parsed = Skill.parse(raw, dirName, dirName, urlStr, baseDir);
                diagnostics.addAll(parsed.diagnostics());
                parsed.skill().ifPresent(skill -> {
                    Map<String, Resource> bundled = discoverBundledResources(skillDirUrl, localSkillDir);
                    skills.add(skill.withContentLoader(new SpringResourceContentLoader(res, localSkillDir, bundled)));
                });
            }
        }
        return new Skill.LoadResult(skills, diagnostics);
    }

    private Map<String, Resource> discoverBundledResources(String skillDirUrl, Path localSkillDir) {
        Map<String, Resource> out = new LinkedHashMap<>();
        try {
            Resource[] candidates = resolver.getResources(skillDirUrl + "**/*");
            Arrays.sort(candidates, Comparator.comparing(SpringSkillSource::safeUrlString));
            for (Resource candidate : candidates) {
                if (!candidate.exists() || !candidate.isReadable()) continue;
                String candidateUrl = safeUrlString(candidate);
                if (!candidateUrl.startsWith(skillDirUrl) || candidateUrl.endsWith("/")) continue;
                String rel = candidateUrl.substring(skillDirUrl.length());
                if (SKILL_FILE.equals(rel) || hasHiddenOrSkippedSegment(rel)) continue;
                if (localSkillDir != null) {
                    Path verified = tryVerifyConfinedLocalFile(localSkillDir, candidate);
                    if (verified == null) continue;
                }
                try {
                    String normalized = Skill.normalizeResourcePath(rel);
                    out.put(normalized, candidate);
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static Path tryResolveRealSkillDir(Resource skillMd) {
        if (!skillMd.isFile()) return null;
        try {
            Path file = skillMd.getFile().toPath().toAbsolutePath().normalize();
            Path parent = file.getParent();
            return parent != null && Files.isDirectory(parent) ? parent.toRealPath() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Path tryVerifyConfinedLocalFile(Path realSkillDir, Resource candidate) {
        if (!candidate.isFile()) return null;
        try {
            Path p = candidate.getFile().toPath().toAbsolutePath().normalize();
            if (Files.isDirectory(p)) return null;
            Path real = p.toRealPath();
            if (!real.startsWith(realSkillDir) || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return real;
        } catch (IOException e) {
            return null;
        }
    }

    private static String toSkillPattern(String location) {
        String resolved = location;
        if (!hasScheme(resolved)) {
            Path p = Path.of(resolved).toAbsolutePath().normalize();
            resolved = p.toUri().toString();
        }
        if (resolved.endsWith(SKILL_FILE)) return resolved;
        if (resolved.endsWith("/**")) return resolved + "/" + SKILL_FILE;
        if (resolved.endsWith("/")) return resolved + "**/" + SKILL_FILE;
        return resolved + "/**/" + SKILL_FILE;
    }

    private static boolean hasScheme(String location) {
        int colon = location.indexOf(':');
        if (colon <= 1) return false; // Windows drive letter like C:\ is not a URI scheme
        int slash = location.indexOf('/');
        int backslash = location.indexOf('\\');
        int sep = (slash >= 0 && backslash >= 0) ? Math.min(slash, backslash) : Math.max(slash, backslash);
        return sep < 0 || colon < sep;
    }

    private static String extractParentDirName(String skillDirUrl) {
        String s = skillDirUrl.endsWith("/") ? skillDirUrl.substring(0, skillDirUrl.length() - 1) : skillDirUrl;
        int slash = s.lastIndexOf('/');
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        try {
            return URI.create(name).getPath();
        } catch (IllegalArgumentException e) {
            return name;
        }
    }

    private static boolean hasHiddenOrSkippedSegment(String rel) {
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.startsWith(".") || SKIPPED_SEGMENTS.contains(seg)) return true;
        }
        return false;
    }

    private static String safeUrlString(Resource resource) {
        try {
            URL url = resource.getURL();
            return url.toString();
        } catch (IOException e) {
            return resource.getDescription();
        }
    }

    private static byte[] readResourceBounded(Resource resource, long maxBytes) throws IOException {
        try (InputStream in = resource.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static final class SpringResourceContentLoader implements Skill.ContentLoader {
        private final Resource skillMd;
        private final Path localSkillDir;
        private final Map<String, Resource> resources;

        SpringResourceContentLoader(Resource skillMd, Path localSkillDir, Map<String, Resource> resources) {
            this.skillMd = skillMd;
            this.localSkillDir = localSkillDir;
            this.resources = resources;
        }

        @Override
        public String loadBody(CancellationToken cancel) throws IOException {
            cancel.throwIfCancelled();
            byte[] bytes = readResourceBounded(skillMd, MAX_SKILL_BYTES);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes): " + safeUrlString(skillMd));
            }
            return Skill.stripFrontmatter(new String(bytes, StandardCharsets.UTF_8));
        }

        @Override
        public boolean supportsResources() {
            return !resources.isEmpty();
        }

        @Override
        public List<Skill.Resource> listResources(CancellationToken cancel) {
            cancel.throwIfCancelled();
            List<Skill.Resource> out = new ArrayList<>(resources.size());
            resources.forEach((path, res) -> {
                long len = -1;
                try {
                    len = res.contentLength();
                } catch (IOException ignored) {
                }
                out.add(new Skill.Resource(path, len));
            });
            return List.copyOf(out);
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws IOException {
            cancel.throwIfCancelled();
            Resource target = resources.get(relativePath);
            if (target == null) return Optional.empty();
            if (localSkillDir != null && tryVerifyConfinedLocalFile(localSkillDir, target) == null) {
                throw new JiException(JiException.Code.TOOL, "Resource escapes skill root directory: " + relativePath);
            }
            byte[] bytes = readResourceBounded(target, maxBytes);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + relativePath + "' exceeds maximum size (" + maxBytes + " bytes)");
            }
            return Optional.of(Skill.decodeTextResource(bytes, relativePath));
        }
    }
}
