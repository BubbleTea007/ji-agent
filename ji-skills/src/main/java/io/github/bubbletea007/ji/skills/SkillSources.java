package io.github.bubbletea007.ji.skills;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLDecoder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

/**
 * Factory for filesystem, classpath, and external resource-tree {@link Skill.Source}
 * implementations with symlink confinement, depth-first nested-skill deduplication, and bounded
 * resource loading.
 */
public final class SkillSources {
    /** Standard Agent Skills workspace directory ({@code .agents/skills}). */
    public static final String STANDARD_SKILLS_DIR = ".agents/skills";

    static final String SKILL_FILE = "SKILL.md";
    static final long MAX_SKILL_BYTES = 512 * 1024;
    private static final int MAX_SCAN_DEPTH = 6;
    private static final int MAX_RESOURCE_DEPTH = 5;

    /**
     * Minimal stream-based descriptor for bridging external resource systems (such as Spring
     * {@code ResourcePatternResolver} / executable fat-JARs) into {@code ji-skills} without
     * duplicating parsing, nesting, or security logic.
     */
    public interface ResourceEntry {
        String uri();

        default Path localFile() {
            return null;
        }

        default long contentLength() {
            return -1;
        }

        InputStream openStream() throws IOException;
    }

    /** Callback resolving sibling resources beneath a discovered {@code SKILL.md} directory URI. */
    @FunctionalInterface
    public interface BundledResourceResolver {
        List<ResourceEntry> listUnder(String skillDirUri) throws IOException;
    }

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
            Path realRoot = realOrNormalized(root);
            Path realSkillsDir = realOrNormalized(skillsDir);
            if (!realSkillsDir.startsWith(realRoot)) {
                return new Skill.LoadResult(
                        List.of(),
                        List.of(Skill.Diagnostic.warning(
                                "", skillsDir.toString(), "Skills directory escapes workspace root: " + skillsDir)));
            }
            if (!Files.isDirectory(realSkillsDir)) return Skill.LoadResult.EMPTY;
            return scanDirectory(realSkillsDir, realRoot, true, realRoot, null);
        };
    }

    /** Discovers skills recursively under {@code directory} with symlink confinement enabled. */
    public static Skill.Source directory(Path directory) {
        return directory(directory, true);
    }

    /** Discovers skills recursively under {@code directory}. */
    public static Skill.Source directory(Path directory, boolean confine) {
        Path root =
                Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        return () -> {
            if (!Files.isDirectory(root)) return Skill.LoadResult.EMPTY;
            Path realRoot = realOrNormalized(root);
            return scanDirectory(realRoot, realRoot, confine, null, null);
        };
    }

    /** Explicit opt-in source for user-global skills under {@code ~/.agents/skills}. */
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

    /**
     * Loads skills from externally discovered {@link ResourceEntry} descriptors (e.g. Spring's
     * {@code ResourcePatternResolver}), applying unified depth-first nested-skill deduplication,
     * hidden/build-dir skipping, bounded reading, and local symlink confinement.
     */
    public static Skill.LoadResult loadResourceEntries(
            List<ResourceEntry> skillMdEntries,
            BundledResourceResolver bundledResolver,
            List<Skill.Diagnostic> initialDiagnostics) {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics =
                initialDiagnostics == null ? new ArrayList<>() : new ArrayList<>(initialDiagnostics);
        if (skillMdEntries == null || skillMdEntries.isEmpty()) {
            return new Skill.LoadResult(skills, diagnostics);
        }

        List<ResourceEntry> sorted = new ArrayList<>(skillMdEntries);
        sorted.sort(Comparator.<ResourceEntry>comparingInt(e -> segmentDepth(e.uri()))
                .thenComparing(ResourceEntry::uri, Comparator.nullsLast(Comparator.naturalOrder())));

        Set<String> seenUris = new HashSet<>();
        List<String> discoveredSkillDirs = new ArrayList<>();
        for (ResourceEntry entry : sorted) {
            String uri = entry.uri();
            if (uri == null || !seenUris.add(uri)) continue;
            if (!uri.endsWith("/" + SKILL_FILE) && !uri.equals(SKILL_FILE)) continue;

            String skillDirUri = uri.substring(0, uri.length() - SKILL_FILE.length());
            if (!skillDirUri.isEmpty() && discoveredSkillDirs.stream().anyMatch(skillDirUri::startsWith)) continue;
            if (!skillDirUri.isEmpty()) discoveredSkillDirs.add(skillDirUri);

            String raw;
            try {
                raw = readBoundedUtf8(entry, MAX_SKILL_BYTES);
            } catch (IOException e) {
                diagnostics.add(Skill.Diagnostic.error("", uri, "Failed to read SKILL.md: " + e.getMessage()));
                continue;
            }
            if (raw == null) {
                diagnostics.add(Skill.Diagnostic.error(
                        "", uri, "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes)"));
                continue;
            }

            Path localSkillDir = resolveRealParentDir(entry.localFile());
            String baseDir = localSkillDir != null ? localSkillDir.toString() : "";
            String dirName = extractParentDirName(skillDirUri);
            Map<String, ResourceEntry> bundled = discoverBundledEntries(skillDirUri, localSkillDir, bundledResolver);
            Skill.ContentLoader loader = new ResourceEntryContentLoader(entry, localSkillDir, bundled);
            Skill.ParseResult parsed = SkillFrontmatter.parse(raw, dirName, dirName, uri, baseDir, loader);
            diagnostics.addAll(parsed.diagnostics());
            parsed.skill().ifPresent(skills::add);
        }
        return new Skill.LoadResult(skills, diagnostics);
    }

    private static Map<String, ResourceEntry> discoverBundledEntries(
            String skillDirUri, Path localSkillDir, BundledResourceResolver resolver) {
        if (resolver == null) return Map.of();
        Map<String, ResourceEntry> out = new LinkedHashMap<>();
        try {
            List<ResourceEntry> candidates = resolver.listUnder(skillDirUri);
            if (candidates == null || candidates.isEmpty()) return Map.of();
            List<ResourceEntry> sorted = new ArrayList<>(candidates);
            sorted.sort(Comparator.comparing(ResourceEntry::uri, Comparator.nullsLast(Comparator.naturalOrder())));
            for (ResourceEntry candidate : sorted) {
                String cUri = candidate.uri();
                if (cUri == null || !cUri.startsWith(skillDirUri) || cUri.endsWith("/")) continue;
                String decodedRel = decodeUriPath(cUri.substring(skillDirUri.length()));
                if (SKILL_FILE.equals(decodedRel) || hasHiddenOrSkippedSegment(decodedRel)) continue;
                if (localSkillDir != null && verifyConfinedLocalFile(localSkillDir, candidate.localFile()) == null) {
                    continue;
                }
                try {
                    out.put(SkillFrontmatter.normalizeResourcePath(decodedRel), candidate);
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static Skill.LoadResult scanDirectory(
            Path scanRoot, Path confineRoot, boolean confine, Path workspaceDisplayRoot, String classpathPrefix) {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        Set<Path> seenRealFiles = new HashSet<>();
        Set<Path> visitedRealDirs = new HashSet<>();
        scanDirRecursive(
                scanRoot,
                scanRoot,
                confineRoot,
                confine,
                workspaceDisplayRoot,
                classpathPrefix,
                0,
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
            Set<Path> seenRealFiles,
            Set<Path> visitedRealDirs,
            List<Skill> skills,
            List<Skill.Diagnostic> diagnostics) {
        if (depth > MAX_SCAN_DEPTH) return;
        Path realDir = realOrNormalized(dir);
        if (confine && !realDir.startsWith(confineRoot)) return;
        if (!visitedRealDirs.add(realDir)) return;

        Path skillFile = dir.resolve(SKILL_FILE);
        if (Files.exists(skillFile)) {
            Path verifiedFile = resolveConfinedRegularFile(confineRoot, skillFile, confine);
            if (verifiedFile != null) {
                Path realFile = realOrNormalized(verifiedFile);
                if (seenRealFiles.add(realFile)) {
                    loadDiskSkill(
                            realFile,
                            realDir,
                            dir,
                            scanRoot,
                            workspaceDisplayRoot,
                            classpathPrefix,
                            skills,
                            diagnostics);
                }
                return;
            }
            diagnostics.add(Skill.Diagnostic.warning(
                    "", skillFile.toString(), "Skipped SKILL.md outside confined root: " + skillFile));
            return;
        }

        Set<String> ignoredNames = readSimpleGitignore(dir);
        List<Path> children = listSortedChildren(dir, diagnostics);
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (isHiddenOrSkipped(name) || ignoredNames.contains(name) || !Files.isDirectory(child)) continue;
            Path resolved = realOrNormalized(child);
            if (confine && !resolved.startsWith(confineRoot)) {
                diagnostics.add(Skill.Diagnostic.warning(
                        "", child.toString(), "Skipped symlinked skill directory escaping root: " + child));
                continue;
            }
            scanDirRecursive(
                    child,
                    scanRoot,
                    confineRoot,
                    confine,
                    workspaceDisplayRoot,
                    classpathPrefix,
                    depth + 1,
                    seenRealFiles,
                    visitedRealDirs,
                    skills,
                    diagnostics);
        }
    }

    private static List<Path> listSortedChildren(Path dir, List<Skill.Diagnostic> diagnostics) {
        List<Path> children = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.forEach(children::add);
        } catch (IOException e) {
            if (diagnostics != null) {
                diagnostics.add(Skill.Diagnostic.warning(
                        "", dir.toString(), "Failed to scan skill directory: " + e.getMessage()));
            }
            return List.of();
        }
        children.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return children;
    }

    private static void loadDiskSkill(
            Path realFile,
            Path realDir,
            Path logicalDir,
            Path scanRoot,
            Path workspaceDisplayRoot,
            String classpathPrefix,
            List<Skill> skills,
            List<Skill.Diagnostic> diagnostics) {
        String location;
        String baseDir;
        if (classpathPrefix != null) {
            Path rel = scanRoot.relativize(logicalDir.resolve(SKILL_FILE));
            location = "classpath:" + classpathPrefix + rel.toString().replace('\\', '/');
            baseDir = "";
        } else if (workspaceDisplayRoot != null && realFile.startsWith(workspaceDisplayRoot)) {
            location = workspaceDisplayRoot.relativize(realFile).toString().replace('\\', '/');
            baseDir = workspaceDisplayRoot.relativize(realDir).toString().replace('\\', '/');
        } else {
            location = realFile.toString();
            baseDir = realDir.toString();
        }
        String dirName =
                logicalDir.getFileName() != null ? logicalDir.getFileName().toString() : "";
        String raw;
        try {
            raw = readUtf8NoFollowBounded(realFile, MAX_SKILL_BYTES);
        } catch (IOException | JiException e) {
            diagnostics.add(Skill.Diagnostic.error("", location, "Failed to read SKILL.md: " + e.getMessage()));
            return;
        }
        if (raw == null) {
            diagnostics.add(Skill.Diagnostic.error(
                    "", location, "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes)"));
            return;
        }
        Skill.ParseResult parsed = SkillFrontmatter.parse(
                raw, dirName, dirName, location, baseDir, new DiskContentLoader(realFile, realDir));
        diagnostics.addAll(parsed.diagnostics());
        parsed.skill().ifPresent(skills::add);
    }

    private static Skill.LoadResult loadFromClasspath(ClassLoader loader, String prefix) {
        List<Skill> skills = new ArrayList<>();
        List<Skill.Diagnostic> diagnostics = new ArrayList<>();
        Set<String> seenRoots = new HashSet<>();
        try {
            List<URL> urls = new ArrayList<>();
            Enumeration<URL> primary = loader.getResources(prefix);
            while (primary.hasMoreElements()) urls.add(primary.nextElement());
            if (prefix.endsWith("/")) {
                Enumeration<URL> fallback = loader.getResources(prefix.substring(0, prefix.length() - 1));
                while (fallback.hasMoreElements()) urls.add(fallback.nextElement());
            }
            if (loader instanceof URLClassLoader ucl) {
                for (URL cpUrl : ucl.getURLs()) {
                    if (cpUrl.toString().endsWith(".jar")) {
                        try {
                            Path jarPath = Path.of(cpUrl.toURI());
                            if (seenRoots.add("jar:" + jarPath)) {
                                try (JarFile jar = new JarFile(jarPath.toFile())) {
                                    collectFromJar(jar, prefix, jarPath.toUri(), skills, diagnostics);
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            for (URL url : urls) {
                String protocol = url.getProtocol();
                if ("file".equals(protocol)) {
                    try {
                        Path dir = Path.of(url.toURI());
                        if (Files.isDirectory(dir)) {
                            Path realDir = realOrNormalized(dir);
                            if (seenRoots.add("file:" + realDir)) {
                                Skill.LoadResult r = scanDirectory(realDir, realDir, true, null, prefix);
                                skills.addAll(r.skills());
                                diagnostics.addAll(r.diagnostics());
                            }
                        }
                    } catch (URISyntaxException e) {
                        diagnostics.add(Skill.Diagnostic.warning(
                                "", url.toString(), "Invalid classpath directory URI: " + e.getMessage()));
                    }
                } else if ("jar".equals(protocol)) {
                    try {
                        JarURLConnection conn = (JarURLConnection) url.openConnection();
                        URI jarUri = conn.getJarFileURL().toURI();
                        String key = "file".equals(jarUri.getScheme()) ? "jar:" + Path.of(jarUri) : "jar:" + jarUri;
                        if (seenRoots.add(key)) {
                            collectFromJar(conn.getJarFile(), prefix, jarUri, skills, diagnostics);
                        }
                    } catch (IOException | URISyntaxException e) {
                        diagnostics.add(Skill.Diagnostic.warning(
                                "", url.toString(), "Failed to inspect JAR skills: " + e.getMessage()));
                    }
                }
            }
        } catch (IOException e) {
            diagnostics.add(Skill.Diagnostic.error(
                    "", "classpath:" + prefix, "Failed to enumerate classpath resources: " + e.getMessage()));
        }
        return new Skill.LoadResult(skills, diagnostics);
    }

    private static void collectFromJar(
            JarFile jar, String prefix, URI jarFileUri, List<Skill> skills, List<Skill.Diagnostic> diagnostics) {
        List<ResourceEntry> skillMdEntries = new ArrayList<>();
        Map<String, List<ResourceEntry>> allByDir = new LinkedHashMap<>();
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || !name.startsWith(prefix)) continue;
            String relToPrefix = name.substring(prefix.length());
            if (hasHiddenOrSkippedSegment(relToPrefix)) continue;
            String uri = "classpath:" + name;
            ResourceEntry re = new JarResourceEntry(jarFileUri, name, uri, entry.getSize());
            if (name.endsWith("/" + SKILL_FILE) || name.equals(prefix + SKILL_FILE)) {
                skillMdEntries.add(re);
            }
            String dir = name.substring(0, name.lastIndexOf('/') + 1);
            allByDir.computeIfAbsent("classpath:" + dir, ignored -> new ArrayList<>())
                    .add(re);
        }
        if (skillMdEntries.isEmpty()) return;
        Skill.LoadResult loaded = loadResourceEntries(
                skillMdEntries,
                skillDirUri -> {
                    List<ResourceEntry> under = new ArrayList<>();
                    allByDir.forEach((dirUri, items) -> {
                        if (dirUri.startsWith(skillDirUri)) under.addAll(items);
                    });
                    return under;
                },
                List.of());
        skills.addAll(loaded.skills());
        diagnostics.addAll(loaded.diagnostics());
    }

    private record JarResourceEntry(URI jarFileUri, String entryName, String uri, long contentLength)
            implements ResourceEntry {
        @Override
        public InputStream openStream() throws IOException {
            if ("file".equals(jarFileUri.getScheme())) {
                byte[] bytes;
                try (JarFile jar = new JarFile(Path.of(jarFileUri).toFile())) {
                    JarEntry je = jar.getJarEntry(entryName);
                    if (je == null) throw new IOException("JAR entry not found: " + entryName);
                    try (InputStream in = jar.getInputStream(je)) {
                        bytes = in.readAllBytes();
                    }
                }
                return new ByteArrayInputStream(bytes);
            }
            return URI.create("jar:" + jarFileUri + "!/" + entryName).toURL().openStream();
        }
    }

    private static String normalizeClasspathBase(String basePath) {
        if (basePath == null) return "";
        String s = basePath.trim().replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        if (!s.isEmpty() && !s.endsWith("/")) s = s + "/";
        return s;
    }

    private static int segmentDepth(String path) {
        if (path == null || path.isEmpty()) return 0;
        int count = 0;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') count++;
        }
        return count;
    }

    private static String extractParentDirName(String skillDirPath) {
        String s = skillDirPath.endsWith("/") ? skillDirPath.substring(0, skillDirPath.length() - 1) : skillDirPath;
        int slash = s.lastIndexOf('/');
        return decodeUriPath(slash >= 0 ? s.substring(slash + 1) : s);
    }

    private static String decodeUriPath(String segment) {
        try {
            return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return segment;
        }
    }

    private static boolean isHiddenOrSkipped(String seg) {
        return seg.isEmpty() || seg.startsWith(".") || SkillFrontmatter.SKIPPED_DIRS.contains(seg);
    }

    private static boolean hasHiddenOrSkippedSegment(String rel) {
        for (String seg : rel.split("/")) {
            if (isHiddenOrSkipped(seg)) return true;
        }
        return false;
    }

    private static Set<String> readSimpleGitignore(Path dir) {
        Path gi = dir.resolve(".gitignore");
        if (!Files.isRegularFile(gi, LinkOption.NOFOLLOW_LINKS)) return Set.of();
        try {
            String content = readUtf8NoFollowBounded(gi, 64 * 1024);
            if (content == null || content.isBlank()) return Set.of();
            Set<String> names = new HashSet<>();
            for (String line : content.split("\r?\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) continue;
                if (t.endsWith("/")) t = t.substring(0, t.length() - 1);
                if (t.startsWith("/")) t = t.substring(1);
                if (!t.contains("/") && !t.contains("*")) names.add(t);
            }
            return names;
        } catch (IOException | JiException e) {
            return Set.of();
        }
    }

    private static Path resolveRealParentDir(Path file) {
        if (file == null) return null;
        try {
            Path parent = file.toAbsolutePath().normalize().getParent();
            return parent != null && Files.isDirectory(parent) ? parent.toRealPath() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Path verifyConfinedLocalFile(Path realSkillDir, Path candidate) {
        if (candidate == null) return null;
        try {
            Path p = candidate.toAbsolutePath().normalize();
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

    private static Path realOrNormalized(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            try {
                return abs.toRealPath();
            } catch (IOException e) {
                return abs;
            }
        }
        Deque<Path> suffix = new ArrayDeque<>();
        Path cur = abs;
        while (cur != null && !Files.exists(cur)) {
            Path name = cur.getFileName();
            if (name != null) suffix.push(name);
            cur = cur.getParent();
        }
        if (cur == null) return abs;
        try {
            Path real = cur.toRealPath();
            while (!suffix.isEmpty()) real = real.resolve(suffix.pop());
            return real;
        } catch (IOException e) {
            return abs;
        }
    }

    private static Path resolveConfinedRegularFile(Path realBase, Path file, boolean confine) {
        try {
            Path real = file.toRealPath();
            if (confine && !real.startsWith(realBase)) return null;
            return Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) ? real : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String readBoundedUtf8(ResourceEntry entry, long maxBytes) throws IOException {
        try (InputStream in = entry.openStream()) {
            byte[] bytes = readStreamBounded(in, maxBytes);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static String readUtf8NoFollowBounded(Path file, long maxBytes) throws IOException {
        byte[] bytes = readBytesNoFollowBounded(file, maxBytes);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] readBytesNoFollowBounded(Path file, long maxBytes) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.TOOL, "Refusing to read through symbolic link: " + file);
        }
        try (InputStream in = Channels.newInputStream(openChannelNoFollow(file, StandardOpenOption.READ))) {
            return readStreamBounded(in, maxBytes);
        }
    }

    private static FileChannel openChannelNoFollow(Path file, OpenOption... options) throws IOException {
        Set<OpenOption> opts = new LinkedHashSet<>(Arrays.asList(options));
        opts.add(LinkOption.NOFOLLOW_LINKS);
        try {
            return FileChannel.open(file, opts);
        } catch (UnsupportedOperationException e) {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                throw new IOException("Filesystem refused NOFOLLOW_LINKS on POSIX platform: " + file, e);
            }
            if (Files.isSymbolicLink(file)) {
                throw new IOException("Refusing to follow symbolic link: " + file);
            }
            opts.remove(LinkOption.NOFOLLOW_LINKS);
            return FileChannel.open(file, opts);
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

    private static final class DiskContentLoader implements Skill.ContentLoader {
        private final Path realSkillFile;
        private final Path realSkillDir;

        DiskContentLoader(Path realSkillFile, Path realSkillDir) {
            this.realSkillFile = realSkillFile;
            this.realSkillDir = realSkillDir;
        }

        @Override
        public String loadBody(CancellationToken cancel) throws IOException {
            cancel.throwIfCancelled();
            String raw = readUtf8NoFollowBounded(realSkillFile, MAX_SKILL_BYTES);
            if (raw == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes): " + realSkillFile);
            }
            return SkillFrontmatter.extract(raw).body();
        }

        @Override
        public boolean supportsResources() {
            List<Skill.Resource> found = new ArrayList<>(1);
            walkResources(realSkillDir, realSkillDir, 0, new HashSet<>(), CancellationToken.none(), found, true);
            return !found.isEmpty();
        }

        @Override
        public List<Skill.Resource> listResources(CancellationToken cancel) {
            cancel.throwIfCancelled();
            List<Skill.Resource> out = new ArrayList<>();
            walkResources(realSkillDir, realSkillDir, 0, new HashSet<>(), cancel, out, false);
            out.sort(Comparator.comparing(Skill.Resource::path));
            return List.copyOf(out);
        }

        private static void walkResources(
                Path root,
                Path current,
                int depth,
                Set<Path> visitedDirs,
                CancellationToken cancel,
                List<Skill.Resource> out,
                boolean stopOnFirst) {
            if (depth > MAX_RESOURCE_DEPTH || (stopOnFirst && !out.isEmpty())) return;
            cancel.throwIfCancelled();
            if (!visitedDirs.add(current)) return;
            for (Path child : listSortedChildren(current, null)) {
                if (stopOnFirst && !out.isEmpty()) return;
                String name = child.getFileName().toString();
                if (isHiddenOrSkipped(name)) continue;
                Path real = realOrNormalized(child);
                if (!real.startsWith(root)) continue;
                String rel = root.relativize(real).toString().replace('\\', '/');
                if (hasHiddenOrSkippedSegment(rel)) continue;
                if (Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
                    walkResources(root, real, depth + 1, visitedDirs, cancel, out, stopOnFirst);
                } else if (Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) && !SKILL_FILE.equals(rel)) {
                    try {
                        out.add(new Skill.Resource(SkillFrontmatter.normalizeResourcePath(rel), Files.size(real)));
                    } catch (IllegalArgumentException | IOException ignored) {
                    }
                }
            }
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws IOException {
            cancel.throwIfCancelled();
            String normalized = SkillFrontmatter.normalizeResourcePath(relativePath);
            Path resolved = realSkillDir.resolve(normalized).normalize();
            if (!resolved.startsWith(realSkillDir)) {
                throw new JiException(JiException.Code.TOOL, "Resource escapes skill directory: " + relativePath);
            }
            if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            Path verified = resolveConfinedRegularFile(realSkillDir, resolved, true);
            if (verified == null) {
                throw new JiException(JiException.Code.TOOL, "Resource escapes skill directory: " + relativePath);
            }
            byte[] bytes = readBytesNoFollowBounded(verified, maxBytes);
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + normalized + "' exceeds maximum size (" + maxBytes + " bytes)");
            }
            return Optional.of(Skill.decodeTextResource(bytes, normalized));
        }
    }

    private static final class ResourceEntryContentLoader implements Skill.ContentLoader {
        private final ResourceEntry skillMd;
        private final Path localSkillDir;
        private final Map<String, ResourceEntry> resources;

        ResourceEntryContentLoader(ResourceEntry skillMd, Path localSkillDir, Map<String, ResourceEntry> resources) {
            this.skillMd = skillMd;
            this.localSkillDir = localSkillDir;
            this.resources = resources == null || resources.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(resources));
        }

        @Override
        public String loadBody(CancellationToken cancel) throws IOException {
            cancel.throwIfCancelled();
            String raw = readBoundedUtf8(skillMd, MAX_SKILL_BYTES);
            if (raw == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "SKILL.md exceeds maximum size (" + MAX_SKILL_BYTES + " bytes): " + skillMd.uri());
            }
            return SkillFrontmatter.extract(raw).body();
        }

        @Override
        public boolean supportsResources() {
            return !resources.isEmpty();
        }

        @Override
        public List<Skill.Resource> listResources(CancellationToken cancel) {
            cancel.throwIfCancelled();
            List<Skill.Resource> out = new ArrayList<>(resources.size());
            resources.forEach((path, entry) -> out.add(new Skill.Resource(path, entry.contentLength())));
            return List.copyOf(out);
        }

        @Override
        public Optional<String> readResource(String relativePath, long maxBytes, CancellationToken cancel)
                throws IOException {
            cancel.throwIfCancelled();
            ResourceEntry target = resources.get(relativePath);
            if (target == null) return Optional.empty();
            byte[] bytes;
            if (localSkillDir != null) {
                Path verified = verifyConfinedLocalFile(localSkillDir, target.localFile());
                if (verified == null) {
                    throw new JiException(
                            JiException.Code.TOOL, "Resource escapes skill root directory: " + relativePath);
                }
                bytes = readBytesNoFollowBounded(verified, maxBytes);
            } else {
                try (InputStream in = target.openStream()) {
                    bytes = readStreamBounded(in, maxBytes);
                }
            }
            if (bytes == null) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "Skill resource '" + relativePath + "' exceeds maximum size (" + maxBytes + " bytes)");
            }
            return Optional.of(Skill.decodeTextResource(bytes, relativePath));
        }
    }
}
