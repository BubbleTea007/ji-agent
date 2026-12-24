package io.github.bubbletea007.ji.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import io.github.bubbletea007.ji.ai.BoundedRegex;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;

/**
 * Package-private filesystem confinement, symlink-escape verification, {@code .gitignore}/{@code .ignore}
 * matching, and workspace file traversal shared by {@link StandardTools} and {@link WorkspaceResources}.
 */
final class WorkspaceFs {
    private static final int MAX_SYMLINK_DEPTH = 40;
    private static final long MAX_IGNORE_BYTES = 256 * 1024;
    private static final Duration IGNORE_REGEX_TIMEOUT = Duration.ofMillis(50);
    private static final Set<String> STRUCTURAL_IGNORED_DIRS = Set.of(".git", ".ji");

    @FunctionalInterface
    interface FileVisitorAction {
        /** Processes one matched file; returns {@code true} to continue walking or {@code false} to terminate. */
        boolean accept(Path verifiedFile, Path relativePath);
    }

    private WorkspaceFs() {}

    /**
     * Resolves {@code p} to its real path when it exists, or resolves its deepest existing ancestor
     * to its real path and re-appends the non-existent suffix (handling symlinked OS roots like
     * macOS {@code /var} -> {@code /private/var} even before a workspace directory is created).
     */
    static Path realOrNormalized(Path p) {
        Path abs = p.toAbsolutePath().normalize();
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

    static Path resolve(Path workspace, String rawPath, boolean confineToWorkspace) {
        Path base = realOrNormalized(Objects.requireNonNull(workspace, "workspace"));
        if (rawPath == null || rawPath.isBlank()) return base;
        Path candidate;
        try {
            candidate = Path.of(rawPath);
        } catch (InvalidPathException e) {
            throw new JiException(JiException.Code.TOOL, "Invalid path: " + rawPath, e);
        }
        Path resolved;
        if (confineToWorkspace) {
            resolved = candidate.isAbsolute()
                    ? realOrNormalized(candidate)
                    : base.resolve(candidate).normalize();
            if (!resolved.startsWith(base)) {
                throw new JiException(JiException.Code.TOOL, "Path escapes workspace root: " + rawPath);
            }
            return resolveConfinedTarget(base, resolved, rawPath, 0);
        }
        return (candidate.isAbsolute() ? candidate : base.resolve(candidate)).normalize();
    }

    static void writeUtf8NoFollow(Path file, String content) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.TOOL, "Refusing to write through symbolic link: " + file);
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (SeekableByteChannel ch = openChannelNoFollow(
                file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
        }
    }

    static String readUtf8NoFollowBounded(Path file, long maxBytes) throws IOException {
        byte[] bytes = readBytesNoFollowBounded(file, maxBytes);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    /** Reads up to {@code maxBytes} without following symlinks; returns {@code null} if the file exceeds {@code maxBytes}. */
    static byte[] readBytesNoFollowBounded(Path file, long maxBytes) throws IOException {
        try (InputStream in = newInputStreamNoFollow(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    static InputStream newInputStreamNoFollow(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.TOOL, "Refusing to read through symbolic link: " + file);
        }
        return Channels.newInputStream(openChannelNoFollow(file, StandardOpenOption.READ));
    }

    static FileChannel openChannelNoFollow(Path file, OpenOption... options) throws IOException {
        Set<OpenOption> opts = new LinkedHashSet<>(Arrays.asList(options));
        opts.add(LinkOption.NOFOLLOW_LINKS);
        try {
            return FileChannel.open(file, opts);
        } catch (UnsupportedOperationException e) {
            // Fail closed on POSIX filesystems where NOFOLLOW_LINKS must be supported.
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

    /**
     * Resolves {@code file} to a verified regular file path (following valid in-workspace symlinks
     * to their real target so callers can open it with {@code NOFOLLOW_LINKS}), or returns {@code null}
     * if it is not a regular file or escapes {@code base} when {@code confine} is {@code true}.
     */
    static Path resolveConfinedRegularFile(Path base, Path file, boolean confine) {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return file;
        }
        if (!Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            return null;
        }
        if (!confine) {
            try {
                return file.toRealPath();
            } catch (IOException e) {
                return null;
            }
        }
        try {
            Path target = resolveConfinedTarget(base, file, file.toString(), 0);
            return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ? target : null;
        } catch (JiException e) {
            return null;
        }
    }

    static void walkWorkspace(
            Path base,
            Path root,
            boolean confine,
            PathMatcher matcher,
            CancellationToken cancel,
            FileVisitorAction onFile)
            throws IOException {
        CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
        IgnoreStack ignore = IgnoreStack.forWalk(base, root);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                effectiveCancel.throwIfCancelled();
                if (!dir.equals(root)
                        && (STRUCTURAL_IGNORED_DIRS.contains(dir.getFileName().toString())
                                || ignore.isIgnored(dir, true, effectiveCancel))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                ignore.enterDirectory(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                effectiveCancel.throwIfCancelled();
                Path verified = resolveConfinedRegularFile(base, file, confine);
                if (verified != null
                        && !isInsideStructuralIgnoredDir(base, verified)
                        && !ignore.isIgnored(file, false, effectiveCancel)
                        && (verified.equals(file) || !ignore.isIgnored(verified, false, effectiveCancel))) {
                    Path rel = root.relativize(file);
                    if (matcher == null || matcher.matches(rel) || matcher.matches(rel.getFileName())) {
                        if (!onFile.accept(verified, rel)) return FileVisitResult.TERMINATE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                ignore.leaveDirectory(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean isInsideStructuralIgnoredDir(Path base, Path target) {
        if (!target.startsWith(base)) return false;
        Path rel = base.relativize(target);
        int count = rel.getNameCount();
        for (int i = 0; i < count - 1; i++) {
            if (STRUCTURAL_IGNORED_DIRS.contains(rel.getName(i).toString())) return true;
        }
        return false;
    }

    private static Path resolveConfinedTarget(Path base, Path candidate, String rawPath, int depth) {
        if (depth > MAX_SYMLINK_DEPTH) {
            throw new JiException(JiException.Code.TOOL, "Too many symbolic link hops: " + rawPath);
        }
        Path norm = candidate.toAbsolutePath().normalize();
        if (!norm.startsWith(base)) {
            throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
        }
        Path rel = base.relativize(norm);
        Path cur = base;
        Path deepestExisting = Files.exists(base, LinkOption.NOFOLLOW_LINKS) ? base : null;
        int count = rel.getNameCount();
        for (int i = 0; i < count; i++) {
            Path part = rel.getName(i);
            if (part.toString().isEmpty()) continue;
            cur = cur.resolve(part);
            if (Files.isSymbolicLink(cur)) {
                Path linkTarget;
                try {
                    Path raw = Files.readSymbolicLink(cur);
                    Path parent = cur.getParent();
                    linkTarget = (raw.isAbsolute() ? raw : (parent != null ? parent.resolve(raw) : raw))
                            .toAbsolutePath()
                            .normalize();
                    if (!linkTarget.startsWith(base) && linkTarget.getParent() != null) {
                        linkTarget = realOrNormalized(linkTarget.getParent()).resolve(linkTarget.getFileName());
                    }
                } catch (IOException e) {
                    throw new JiException(JiException.Code.TOOL, "Failed to inspect symlink: " + rawPath, e);
                }
                if (!linkTarget.startsWith(base)) {
                    throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
                }
                Path combined = linkTarget;
                for (int j = i + 1; j < count; j++) combined = combined.resolve(rel.getName(j));
                return resolveConfinedTarget(base, combined, rawPath, depth + 1);
            }
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                deepestExisting = cur;
            }
        }
        if (deepestExisting != null) {
            try {
                Path realDeepest = deepestExisting.toRealPath();
                if (!realDeepest.startsWith(base)) {
                    throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
                }
                if (deepestExisting.equals(cur)) return realDeepest;
                return realDeepest.resolve(deepestExisting.relativize(cur));
            } catch (IOException e) {
                throw new JiException(JiException.Code.TOOL, "Failed to verify path: " + rawPath, e);
            }
        }
        return cur;
    }

    /** Hierarchical {@code .gitignore} / {@code .ignore} matcher (ripgrep/fd semantics). */
    static final class IgnoreStack {
        private record Rule(boolean negated, boolean dirOnly, boolean anchored, Pattern regex) {}

        private record Frame(Path dir, List<Rule> rules) {}

        private final List<Frame> frames = new ArrayList<>();
        private final Deque<Path> pushedDirs = new ArrayDeque<>();

        static IgnoreStack forWalk(Path workspaceBase, Path walkRoot) {
            IgnoreStack stack = new IgnoreStack();
            Path normBase = workspaceBase.toAbsolutePath().normalize();
            Path normRoot = walkRoot.toAbsolutePath().normalize();
            if (normRoot.startsWith(normBase) && !normRoot.equals(normBase)) {
                Path cur = normBase;
                Path rel = normBase.relativize(normRoot);
                for (int i = 0; i < rel.getNameCount() - 1; i++) {
                    stack.loadInto(cur);
                    cur = cur.resolve(rel.getName(i));
                }
                stack.loadInto(cur);
            }
            return stack;
        }

        void enterDirectory(Path dir) {
            if (loadInto(dir)) pushedDirs.push(dir);
        }

        void leaveDirectory(Path dir) {
            if (!pushedDirs.isEmpty() && pushedDirs.peek().equals(dir)) {
                pushedDirs.pop();
                frames.removeLast();
            }
        }

        boolean isIgnored(Path path, boolean isDirectory, CancellationToken cancel) {
            if (frames.isEmpty()) return false;
            boolean ignored = false;
            Path normPath = path.toAbsolutePath().normalize();
            for (Frame frame : frames) {
                if (!normPath.startsWith(frame.dir()) || normPath.equals(frame.dir())) continue;
                String rel = frame.dir().relativize(normPath).toString().replace('\\', '/');
                String name = normPath.getFileName().toString();
                for (Rule rule : frame.rules()) {
                    if (rule.dirOnly() && !isDirectory) continue;
                    boolean matched = rule.anchored()
                            ? safeMatch(rule.regex(), rel, cancel)
                            : (safeMatch(rule.regex(), name, cancel) || safeMatch(rule.regex(), rel, cancel));
                    if (matched) ignored = !rule.negated();
                }
            }
            return ignored;
        }

        private static boolean safeMatch(Pattern regex, String input, CancellationToken cancel) {
            try {
                return BoundedRegex.find(regex, input, IGNORE_REGEX_TIMEOUT, cancel);
            } catch (JiException e) {
                if (e.code() == JiException.Code.TIMEOUT) return false;
                throw e;
            }
        }

        private boolean loadInto(Path dir) {
            List<Rule> parsed = new ArrayList<>();
            readIgnoreFile(dir.resolve(".gitignore"), parsed);
            readIgnoreFile(dir.resolve(".ignore"), parsed);
            if (parsed.isEmpty()) return false;
            frames.add(new Frame(dir.toAbsolutePath().normalize(), List.copyOf(parsed)));
            return true;
        }

        private static void readIgnoreFile(Path file, List<Rule> out) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
            try {
                String content = readUtf8NoFollowBounded(file, MAX_IGNORE_BYTES);
                if (content == null) return;
                for (String raw : content.split("\n", -1)) {
                    Rule r = parseRule(raw);
                    if (r != null) out.add(r);
                }
            } catch (IOException | JiException ignored) {
            }
        }

        private static Rule parseRule(String rawLine) {
            if (rawLine == null) return null;
            String line = stripTrailingUnescapedSpaces(
                    rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine);
            if (line.isBlank() || line.startsWith("#")) return null;
            boolean negated = false;
            if (line.startsWith("!")) {
                negated = true;
                line = line.substring(1);
            } else if (line.startsWith("\\#") || line.startsWith("\\!")) {
                line = line.substring(1);
            }
            if (line.isEmpty()) return null;
            boolean dirOnly = line.endsWith("/");
            if (dirOnly) line = line.substring(0, line.length() - 1);
            if (line.isEmpty()) return null;
            boolean anchored = line.indexOf('/') >= 0;
            if (line.startsWith("/")) line = line.substring(1);
            if (line.isEmpty()) return null;
            Pattern regex = globToRegex(line);
            return regex == null ? null : new Rule(negated, dirOnly, anchored, regex);
        }

        private static String stripTrailingUnescapedSpaces(String s) {
            int end = s.length();
            while (end > 0 && s.charAt(end - 1) == ' ') {
                if (end >= 2 && s.charAt(end - 2) == '\\') break;
                end--;
            }
            return s.substring(0, end).replace("\\ ", " ");
        }

        private static Pattern globToRegex(String glob) {
            StringBuilder sb = new StringBuilder("^");
            int len = glob.length();
            for (int i = 0; i < len; i++) {
                char c = glob.charAt(i);
                if (c == '*') {
                    if (i + 1 < len && glob.charAt(i + 1) == '*') {
                        if (i + 2 < len && glob.charAt(i + 2) == '/') {
                            sb.append("(?:.*/)?");
                            i += 2;
                        } else {
                            sb.append(".*");
                            i++;
                        }
                    } else {
                        sb.append("[^/]*");
                    }
                } else if (c == '?') {
                    sb.append("[^/]");
                } else if (c == '[') {
                    int close = glob.indexOf(']', i + 1);
                    if (close > i + 1) {
                        String cls = glob.substring(i + 1, close);
                        sb.append('[');
                        int start = 0;
                        if (cls.startsWith("!")) {
                            sb.append('^');
                            start = 1;
                        }
                        for (int j = start; j < cls.length(); j++) {
                            char ch = cls.charAt(j);
                            if (ch == '\\' || ch == '[') sb.append('\\');
                            sb.append(ch);
                        }
                        sb.append(']');
                        i = close;
                    } else {
                        sb.append("\\[");
                    }
                } else if ("\\.^$+(){}|".indexOf(c) >= 0) {
                    sb.append('\\').append(c);
                } else {
                    sb.append(c);
                }
            }
            sb.append('$');
            try {
                return Pattern.compile(sb.toString());
            } catch (PatternSyntaxException e) {
                return null;
            }
        }
    }
}
