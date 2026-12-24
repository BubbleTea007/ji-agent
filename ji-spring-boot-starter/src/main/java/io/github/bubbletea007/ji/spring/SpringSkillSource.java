package io.github.bubbletea007.ji.spring;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import io.github.bubbletea007.ji.skills.Skill;
import io.github.bubbletea007.ji.skills.SkillSources;

/**
 * Thin adapter bridging Spring's {@link ResourcePatternResolver} (supporting {@code classpath*:},
 * {@code file:}, and Spring Boot nested executable JARs) into {@link SkillSources#loadResourceEntries}.
 */
final class SpringSkillSource implements Skill.Source {
    private static final String SKILL_FILE = "SKILL.md";

    private final ResourcePatternResolver resolver;
    private final List<String> locations;

    SpringSkillSource(ResourcePatternResolver resolver, List<String> locations) {
        this.resolver = resolver;
        this.locations = List.copyOf(locations);
    }

    @Override
    public Skill.LoadResult load() {
        List<SkillSources.ResourceEntry> entries = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        for (String rawLocation : locations) {
            if (rawLocation == null || rawLocation.isBlank()) continue;
            try {
                for (Resource res : resolver.getResources(toSkillPattern(rawLocation.trim()))) {
                    if (res.exists() && res.isReadable()) entries.add(adapt(res));
                }
            } catch (IOException e) {
                diagnostics.add(Skill.Diagnostic.warning(
                        "", rawLocation, "Failed to scan skill location '" + rawLocation + "': " + e.getMessage()));
            }
        }
        return SkillSources.loadResourceEntries(entries, this::listBundled, diagnostics);
    }

    private List<SkillSources.ResourceEntry> listBundled(String skillDirUri) throws IOException {
        Resource[] matched = resolver.getResources(skillDirUri + "**/*");
        List<SkillSources.ResourceEntry> out = new ArrayList<>(matched.length);
        for (Resource res : matched) {
            if (res.exists() && res.isReadable()) out.add(adapt(res));
        }
        return out;
    }

    private static SkillSources.ResourceEntry adapt(Resource res) {
        String uri = safeUrlString(res);
        return new SkillSources.ResourceEntry() {
            @Override
            public String uri() {
                return uri;
            }

            @Override
            public Path localFile() {
                if (!res.isFile()) return null;
                try {
                    return res.getFile().toPath();
                } catch (IOException e) {
                    return null;
                }
            }

            @Override
            public long contentLength() {
                try {
                    return res.contentLength();
                } catch (IOException e) {
                    return -1;
                }
            }

            @Override
            public InputStream openStream() throws IOException {
                return res.getInputStream();
            }
        };
    }

    private static String toSkillPattern(String location) {
        String resolved = location;
        if (!hasScheme(resolved)) {
            try {
                resolved =
                        Path.of(resolved).toAbsolutePath().normalize().toUri().toString();
            } catch (InvalidPathException e) {
                throw new JiConfigurationException(
                        "Invalid ji.skills.locations entry '" + location + "': " + e.getMessage(),
                        "Set ji.skills.locations entries to valid Spring resource URIs or filesystem paths.");
            }
        }
        if (resolved.endsWith(SKILL_FILE)) return resolved;
        if (resolved.endsWith("/**")) return resolved + "/" + SKILL_FILE;
        if (resolved.endsWith("/") || resolved.endsWith(":")) return resolved + "**/" + SKILL_FILE;
        return resolved + "/**/" + SKILL_FILE;
    }

    private static boolean hasScheme(String location) {
        int colon = location.indexOf(':');
        if (colon <= 1) return false;
        int slash = location.indexOf('/');
        int backslash = location.indexOf('\\');
        int sep = (slash >= 0 && backslash >= 0) ? Math.min(slash, backslash) : Math.max(slash, backslash);
        return sep < 0 || colon < sep;
    }

    private static String safeUrlString(Resource resource) {
        try {
            URL url = resource.getURL();
            return url.toString();
        } catch (IOException e) {
            return resource.getDescription();
        }
    }
}
