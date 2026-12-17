package io.github.bubbletea007.ji.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.middleware.Skill;

/**
 * Factory for filesystem and classpath {@link Skill.Source} implementations built on
 * {@link WorkspaceFs} confinement, symlink-escape verification, and {@code .gitignore} semantics.
 */
public final class SkillSources {
    /** Standard Agent Skills workspace directory ({@code .agents/skills}). */
    public static final String STANDARD_SKILLS_DIR = ".agents/skills";

    private static final String SKILL_FILE = "SKILL.md";
    private static final long MAX_SKILL_BYTES = 512 * 1024;
    private static final int MAX_SCAN_DEPTH = 6;
    private static final int MAX_RESOURCE_DEPTH = 5;
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", ".ji", "node_modules", "target", "build");

    private SkillSources() {}

    /**
     * Discovers skills under {@code <workspace>/.agents/skills}, strictly confined inside
     * {@code workspace} so symlinks escaping the workspace root are never loaded.
     */
    public static Skill.Source workspace(Path workspace) {
        Path root =
                Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        return () -> {
            Path skillsDir = root.resolve(STANDARD_SKILLS_DIR);
            if (!Files.exists(skillsDir)) return Skill.LoadResult.EMPTY;
            Path realRoot = WorkspaceFs.realOrNormalized(root);
            Path verifiedDir;
            try {
                verifiedDir = WorkspaceFs.resolve(root, STANDARD_SKILLS_DIR, true);
            } catch (JiException e) {
                return new Skill.LoadResult(
                        List.of(),
                        List.of(new Skill.Diagnostic(
                                Skill.Diagnostic.Severity.WARNING,
                                Skill.Diagnostic.Kind.IO,
                                "",
                                skillsDir.toString(),
                                e.getMessage())));
            }
            if (!Files.isDirectory(verifiedDir)) return Skill.LoadResult.EMPTY;
            return scanDirectory(verifiedDir, realRoot, true, realRoot, null);
        };
    }

    /** Discovers skills recursively under {@code directory} with symlink confinement enabled. */
    public static Skill.Source directory(Path directory) {
        return directory(directory, true);
    }

    /**
     * Discovers skills recursively under {@code directory}.
     *
     * <p>When {@code confine} is {@code true}, symlinks pointing outside {@code directory} are
     * rejected. Regardless of {@code confine}, Tier 3 {@code read_skill_resource} reads are always
     * confined inside each individual skill's own real root directory.
     */
    public static Skill.Source directory(Path directory, boolean confine) {
        Path root =
                Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        return () -> {
            if (!Files.isDirectory(root)) return Skill.LoadResult.EMPTY;
            Path realRoot = WorkspaceFs.realOrNormalized(root);
            return scanDirectory(realRoot, realRoot, confine, null, null);
        };
    }

    /**
     * Explicit opt-in source for user-global skills under {@code ~/.agents/skills}.
     *
     * <p>Follows symlinked skill folders inside {@code ~/.agents/skills} (e.g. dotfiles or
     * package-managed skills) while strictly confining Tier 3 resource reads inside each skill's
     * own directory. Never enabled implicitly by {@link Workspace}.
     */
    public static Skill.Source userHome() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) return () -> Skill.LoadResult.EMPTY;
        return directory(Path.of(home).resolve(STANDARD_SKILLS_DIR), false);
    }

    /** Discovers skills packaged on the current thread context classpath under {@code basePath}. */
    public static Skill.Source classpath(String basePath) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        return classpath(cl != null ? cl : SkillSources.class.getClassLoader(), basePath);
    }

    /** Discovers skills packaged on {@code loader}'s classpath under {@code basePath} (exploded dirs and JARs). */
    public static Skill.Source classpath(ClassLoader loader, String basePath) {
        ClassLoader effectiveLoader = Objects.requireNonNull(loader, "loader");
        String prefix = normalizeClasspathBase(basePath);
        return () -> loadFromClasspath(effectiveLoader, prefix);
    }

    private static Skill.LoadResult scanDirectory(
            Path scanRoot, Path confineRoot, boolean confine, Path workspaceDisplayRoot, String classpathPrefix) {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        Set<Path> seenRealFiles = new HashSet<>();
        Set<Path> visitedRealDirs = new HashSet<>();
        WorkspaceFs.IgnoreStack ignore = WorkspaceFs.IgnoreStack.forWalk(confineRoot, scanRoot);
        scanDirRecursive(
                scanRoot,
                scanRoot,
                confineRoot,
                confine,
                workspaceDisplayRoot,
                classpathPrefix,
                0,
                ignore,
                seenRealFiles,
                visitedRealDirs,
                skills,
                diagnostics);
        return new Skill.LoadResult(skills, diagnostics);
    }

    private static void scanDirRecursive(
            Path dir,
            Path scanRoot,
            Path confineRoot,
            boolean confine,
            Path workspaceDisplayRoot,
            String classpathPrefix,
            int depth,
            WorkspaceFs.IgnoreStack ignore,
            Set<Path> seenRealFiles,
            Set<Path> visitedRealDirs,
            List<Skill> skills,
            List<Skill.Diagnostic> diagnostics) {
        if (depth > MAX_SCAN_DEPTH) return;
        Path realDir = WorkspaceFs.realOrNormalized(dir);
        if (confine && !realDir.startsWith(confineRoot)) return;
        if (!visitedRealDirs.add(realDir)) return;

        ignore.enterDirectory(realDir);
        try {
            Path skillFile = dir.resolve(SKILL_FILE);
            if (Files.exists(skillFile)) {
                Path verifiedFile = WorkspaceFs.resolveConfinedRegularFile(confineRoot, skillFile, confine);
                if (verifiedFile != null && !ignore.isIgnored(skillFile, false, CancellationToken.none())) {
                    Path realFile = WorkspaceFs.realOrNormalized(verifiedFile);
                    if (seenRealFiles.add(realFile)) {
                        loadSkillFile(
                                dir,
                                realDir,
                                realFile,
                                scanRoot,
                                workspaceDisplayRoot,
                                classpathPrefix,
                                skills,
                                diagnostics);
                    }
                    // Spec rule: once a directory contains SKILL.md, treat it as a skill root and do not recurse.
                    return;
                }
            }

            List<Path> children;
            try (Stream<Path> list = Files.list(dir)) {
                children = list.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
            } catch (IOException e) {
                diagnostics.add(new Skill.Diagnostic(
                        Skill.Diagnostic.Severity.WARNING,
                        Skill.Diagnostic.Kind.IO,
                        "",
                        dir.toString(),
                        "Failed to list directory: " + e.getMessage()));
                return;
            }

            for (Path child : children) {
                String name = child.getFileName().toString();
                if (name.startsWith(".") || SKIPPED_DIRS.contains(name)) continue;
                boolean isDir;
                if (Files.isSymbolicLink(child)) {
                    if (!Files.isDirectory(child)) continue;
                    Path resolved = WorkspaceFs.realOrNormalized(child);
                    if (confine && !resolved.startsWith(confineRoot)) continue;
                    isDir = true;
                } else {
                    isDir = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
                }
                if (!isDir) continue;
                if (ignore.isIgnored(child, true, CancellationToken.none())) continue;
                scanDirRecursive(
                        child,
                        scanRoot,
                        confineRoot,
                        confine,
                        workspaceDisplayRoot,
                        classpathPrefix,
                        depth + 1,
                        ignore,
                        seenRealFiles,
                        visitedRealDirs,
                        skills,
                        diagnostics);
            }
        } finally {
            ignore.leaveDirectory(realDir);
        }
    }

    private static void loadSkillFile(
            Path logicalDir,
            Path realDir,
            Path realFile,
            Path scanRoot,
            Path workspaceDisplayRoot,
            String classpathPrefix,
            List<Skill> skills,
            List<Skill.Diagnostic> diagnostics) {
        String location;
        String baseDir;
        if (classpathPrefix != null) {
            String relFile = toPosix(scanRoot.relativize(logicalDir.resolve(SKILL_FILE)));
            location = "classpath:" + (classpathPrefix.isEmpty() ? relFile : classpathPrefix + "/" + relFile);
            baseDir = "";
        } else if (workspaceDisplayRoot != null && realFile.startsWith(workspaceDisplayRoot)) {
            location = toPosix(workspaceDisplayRoot.relativize(realFile));
            baseDir = toPosix(workspaceDisplayRoot.relativize(realDir));
        } else {
            location = realFile.toString();
            baseDir = realDir.toString();
        }

        String raw;
        try {
            raw = WorkspaceFs.readUtf8NoFollowBounded(realFile, MAX_SKILL_BYTES);
        } catch (IOException | JiException e) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.IO,
                    "",
                    location,
                    "Failed to read SKILL.md: " + e.getMessage()));
            return;
        }
        if (raw == null) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.IO,
                    "",
                    location,
                    "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes)"));
            return;
        }

        String parentDirName =
                logicalDir.getFileName() != null ? logicalDir.getFileName().toString() : "";
        Skill.ParseResult parsed = Skill.parse(raw, parentDirName, parentDirName, location, baseDir);
        diagnostics.addAll(parsed.diagnostics());
        parsed.skill().ifPresent(skill -> {
            boolean hasResources = hasBundledResources(realDir);
            skills.add(skill.withContentLoader(new FileSystemContentLoader(realDir, realFile, hasResources)));
        });
    }

    private static boolean hasBundledResources(Path realSkillDir) {
        try (Stream<Path> entries = Files.list(realSkillDir)) {
            return entries.anyMatch(p -> {
                String name = p.getFileName().toString();
                return !SKILL_FILE.equals(name) && !name.startsWith(".") && !SKIPPED_DIRS.contains(name);
            });
        } catch (IOException e) {
            return false;
        }
    }

    private static Skill.LoadResult loadFromClasspath(ClassLoader loader, String prefix) {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        Set<String> scannedDirs = new HashSet<>();
        Set<String> scannedJars = new HashSet<>();
        List<URL> candidates = new ArrayList<>();
        try {
            Enumeration<URL> urls = loader.getResources(prefix);
            while (urls.hasMoreElements()) candidates.add(urls.nextElement());
            if (!prefix.isEmpty()) {
                Enumeration<URL> slashUrls = loader.getResources(prefix + "/");
                while (slashUrls.hasMoreElements()) candidates.add(slashUrls.nextElement());
            }
        } catch (IOException e) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.IO,
                    "",
                    "classpath:" + prefix,
                    "Failed to enumerate classpath resources: " + e.getMessage()));
            return new Skill.LoadResult(skills, diagnostics);
        }
        // Also inspect JAR URLs on URLClassLoader directly to handle JARs built without explicit directory entries.
        if (loader instanceof URLClassLoader ucl) {
            for (URL u : ucl.getURLs()) {
                if ("file".equals(u.getProtocol()) && u.getPath().endsWith(".jar")) {
                    try {
                        candidates.add(URI.create("jar:" + u.toURI() + "!/").toURL());
                    } catch (IOException | URISyntaxException ignored) {
                    }
                }
            }
        }
        for (URL url : candidates) {
            String protocol = url.getProtocol();
            if ("file".equals(protocol)) {
                try {
                    Path dir = Path.of(url.toURI()).toAbsolutePath().normalize();
                    if (Files.isDirectory(dir)) {
                        Path realDir = WorkspaceFs.realOrNormalized(dir);
                        if (scannedDirs.add(realDir.toString())) {
                            Skill.LoadResult res = scanDirectory(realDir, realDir, true, null, prefix);
                            skills.addAll(res.skills());
                            diagnostics.addAll(res.diagnostics());
                        }
                    }
                } catch (URISyntaxException e) {
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.WARNING,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            url.toString(),
                            "Invalid classpath directory URL: " + e.getMessage()));
                }
            } else if ("jar".equals(protocol)) {
                String spec = url.getFile();
                int sep = spec.indexOf("!/");
                String jarKey = sep >= 0 ? spec.substring(0, sep) : spec;
                if (scannedJars.add(jarKey)) {
                    loadFromJarUrl(url, loader, prefix, skills, diagnostics);
                }
            }
        }
        return new Skill.LoadResult(skills, diagnostics);
    }

    private static void loadFromJarUrl(
            URL url, ClassLoader loader, String prefix, List<Skill> skills, List<Skill.Diagnostic> diagnostics) {
        try {
            JarURLConnection conn = (JarURLConnection) url.openConnection();
            JarFile jar = conn.getJarFile();
            String dirPrefix = prefix.isEmpty() ? "" : prefix + "/";
            List<JarEntry> allEntries = new ArrayList<>();
            Enumeration<JarEntry> en = jar.entries();
            while (en.hasMoreElements()) {
                JarEntry entry = en.nextElement();
                if (!entry.isDirectory() && entry.getName().startsWith(dirPrefix)) {
                    allEntries.add(entry);
                }
            }
            allEntries.sort(Comparator.comparing(JarEntry::getName));

            List<String> skillDirs = new ArrayList<>();
            for (JarEntry entry : allEntries) {
                String name = entry.getName();
                if (name.equals(SKILL_FILE) || name.endsWith("/" + SKILL_FILE)) {
                    String skillDir = name.substring(0, name.length() - SKILL_FILE.length());
                    // Do not treat nested SKILL.md inside an already-discovered skill directory as a separate skill.
                    boolean nested = skillDirs.stream().anyMatch(skillDir::startsWith);
                    if (!nested) skillDirs.add(skillDir);
                }
            }

            Map<String, List<Skill.Resource>> resourcesBySkillDir = new LinkedHashMap<>();
            for (String skillDir : skillDirs) resourcesBySkillDir.put(skillDir, new ArrayList<>());
            for (JarEntry entry : allEntries) {
                String name = entry.getName();
                for (String skillDir : skillDirs) {
                    if (name.startsWith(skillDir) && !name.equals(skillDir + SKILL_FILE)) {
                        String rel = name.substring(skillDir.length());
                        if (!hasHiddenOrSkippedSegment(rel)) {
                            try {
                                resourcesBySkillDir.get(skillDir).add(new Skill.Resource(rel, entry.getSize()));
                            } catch (IllegalArgumentException ignored) {
                            }
                        }
                        break;
                    }
                }
            }

            for (String skillDir : skillDirs) {
                String skillResource = skillDir + SKILL_FILE;
                String location = "classpath:" + skillResource;
                byte[] bytes = readClasspathBounded(loader, skillResource, MAX_SKILL_BYTES);
                if (bytes == null) {
                    diagnostics.add(new Skill.Diagnostic(
                            Skill.Diagnostic.Severity.ERROR,
                            Skill.Diagnostic.Kind.IO,
                            "",
                            location,
                            "Classpath SKILL.md unreadable or exceeds maximum size (" + MAX_SKILL_BYTES + " bytes)"));
                    continue;
                }
                String raw = new String(bytes, StandardCharsets.UTF_8);
                String trimmedDir = skillDir.endsWith("/") ? skillDir.substring(0, skillDir.length() - 1) : skillDir;
                int slash = trimmedDir.lastIndexOf('/');
                String dirName = slash >= 0 ? trimmedDir.substring(slash + 1) : trimmedDir;
                Skill.ParseResult parsed = Skill.parse(raw, dirName, dirName, location, "");
                diagnostics.addAll(parsed.diagnostics());
                List<Skill.Resource> bundled = List.copyOf(resourcesBySkillDir.get(skillDir));
                parsed.skill()
                        .ifPresent(skill -> skills.add(
                                skill.withContentLoader(new ClasspathContentLoader(loader, skillDir, bundled))));
            }
        } catch (IOException e) {
            diagnostics.add(new Skill.Diagnostic(
                    Skill.Diagnostic.Severity.ERROR,
                    Skill.Diagnostic.Kind.IO,
                    "",
                    url.toString(),
                    "Failed to scan JAR skill source: " + e.getMessage()));
        }
    }

    private static boolean hasHiddenOrSkippedSegment(String relPath) {
        for (String seg : relPath.split("/")) {
            if (seg.isEmpty() || seg.startsWith(".") || SKIPPED_DIRS.contains(seg)) return true;
        }
        return false;
    }

    private static byte[] readClasspathBounded(ClassLoader loader, String resourcePath, long maxBytes)
            throws IOException {
        try (InputStream in = loader.getResourceAsStream(resourcePath)) {
            if (in == null) return null;
            return readStreamBounded(in, maxBytes);
        }
    }

    private static byte[] readStreamBounded(InputStream in, long maxBytes) throws IOException {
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

    private static String normalizeClasspathBase(String raw) {
        Objects.requireNonNull(raw, "basePath");
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.contains("..")) {
            throw new IllegalArgumentException("Invalid classpath basePath: " + raw);
        }
        return s;
    }

    private static String toPosix(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static final class FileSystemContentLoader implements Skill.ContentLoader {
        private final Path realSkillDir;
        private final Path realSkillFile;
        private final boolean hasResources;

        FileSystemContentLoader(Path realSkillDir, Path realSkillFile, boolean hasResources) {
            this.realSkillDir = realSkillDir;
            this.realSkillFile = realSkillFile;
            this.hasResources = hasResources;
        }

        @Override
        public String loadBody(CancellationToken cancel) throws IOException {
            cancel.throwIfCancelled();
            String raw = WorkspaceFs.readUtf8NoFollowBounded(realSkillFile, MAX_SKILL_BYTES);
            if (raw == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes): " + realSkillFile);
            }
            return Skill.stripFrontmatter(raw);
        }

        @Override
        public boolean supportsResources() {
            return hasResources;
        }

        @Override
        public List<Skill.Resource> listResources(CancellationToken cancel) throws IOException {
            if (!hasResources) return List.of();
            List<Skill.Resource> out = new ArrayList<>();
            WorkspaceFs.walkWorkspace(realSkillDir, realSkillDir, true, null, cancel, (verified, rel) -> {
                if (rel.getNameCount() > MAX_RESOURCE_DEPTH) return true;
                String posix = toPosix(rel);
                if (SKILL_FILE.equals(posix) || hasHiddenOrSkippedSegment(posix)) return true;
                try {
                    long size = Files.size(verified);
                    out.add(new Skill.Resource(posix, size));
                } catch (IOException | IllegalArgumentException ignored) {
                }
                return true;
            });
            out.sort(Comparator.comparing(Skill.Resource::path));
            return List.copyOf(out);
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws IOException {
            cancel.throwIfCancelled();
            Path resolved = WorkspaceFs.resolve(realSkillDir, relativePath, true);
            Path verified = WorkspaceFs.resolveConfinedRegularFile(realSkillDir, resolved, true);
            if (verified == null) return Optional.empty();
            byte[] bytes = WorkspaceFs.readBytesNoFollowBounded(verified, maxBytes);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + relativePath + "' exceeds maximum size (" + maxBytes + " bytes)");
            }
            return Optional.of(Skill.decodeTextResource(bytes, relativePath));
        }
    }

    private static final class ClasspathContentLoader implements Skill.ContentLoader {
        private final ClassLoader loader;
        private final String skillDirPrefix;
        private final List<Skill.Resource> resources;
        private final Set<String> allowedPaths;

        ClasspathContentLoader(ClassLoader loader, String skillDirPrefix, List<Skill.Resource> resources) {
            this.loader = loader;
            this.skillDirPrefix = skillDirPrefix;
            this.resources = resources;
            Set<String> paths = new HashSet<>(resources.size());
            for (Skill.Resource r : resources) paths.add(r.path());
            this.allowedPaths = paths;
        }

        @Override
        public String loadBody(CancellationToken cancel) throws IOException {
            cancel.throwIfCancelled();
            byte[] bytes = readClasspathBounded(loader, skillDirPrefix + SKILL_FILE, MAX_SKILL_BYTES);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Classpath SKILL.md unreadable or exceeds maximum size: classpath:" + skillDirPrefix
                                + SKILL_FILE);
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
            return resources;
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws IOException {
            cancel.throwIfCancelled();
            if (!allowedPaths.contains(relativePath)) return Optional.empty();
            byte[] bytes = readClasspathBounded(loader, skillDirPrefix + relativePath, maxBytes);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + relativePath + "' exceeds maximum size (" + maxBytes + " bytes)");
            }
            return Optional.of(Skill.decodeTextResource(bytes, relativePath));
        }
    }
}
