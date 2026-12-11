package io.github.bubbletea007.ji.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.JiException;

/**
 * Package-private filesystem confinement, symlink-escape verification, {@code .gitignore}/{@code .ignore}
 * matching, and workspace file traversal shared by {@link StandardTools} and {@link WorkspaceResources}.
 */
final class WorkspaceFs {
    private static final int MAX_SYMLINK_DEPTH = 40;
    private static final Set<String> STRUCTURAL_IGNORED_DIRS = Set.of(".git", ".ji");

    @FunctionalInterface
    interface FileVisitorAction {
        /** Processes one matched file; returns {@code true} to continue walking or {@code false} to terminate. */
        boolean accept(Path file, Path relativePath);
    }

    private WorkspaceFs() {}

    static Path realOrNormalized(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        try {
            return Files.exists(abs) ? abs.toRealPath() : abs;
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
        Path resolved = (candidate.isAbsolute() ? candidate : base.resolve(candidate)).normalize();
        if (confineToWorkspace) {
            if (!resolved.startsWith(base)) {
                throw new JiException(JiException.Code.TOOL, "Path escapes workspace root: " + rawPath);
            }
            return resolveConfinedTarget(base, resolved, rawPath, 0);
        }
        return resolved;
    }

    static void writeUtf8NoFollow(Path file, String content) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.TOOL, "Refusing to write through symbolic link: " + file);
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (SeekableByteChannel ch = openNoFollow(
                file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
        }
    }

    static String readUtf8NoFollow(Path file) throws IOException {
        return new String(readBytesNoFollow(file), StandardCharsets.UTF_8);
    }

    static byte[] readBytesNoFollow(Path file) throws IOException {
        try (InputStream in = newInputStreamNoFollow(file)) {
            return in.readAllBytes();
        }
    }

    static InputStream newInputStreamNoFollow(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.TOOL, "Refusing to read through symbolic link: " + file);
        }
        return Channels.newInputStream(openNoFollow(file, StandardOpenOption.READ));
    }

    static SeekableByteChannel openNoFollow(Path file, OpenOption... options) throws IOException {
        Set<OpenOption> opts = new LinkedHashSet<>(Arrays.asList(options));
        opts.add(LinkOption.NOFOLLOW_LINKS);
        try {
            return Files.newByteChannel(file, opts);
        } catch (UnsupportedOperationException e) {
            // Fail closed on POSIX filesystems where NOFOLLOW_LINKS must be supported.
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                throw new IOException("Filesystem refused NOFOLLOW_LINKS on POSIX platform: " + file, e);
            }
            if (Files.isSymbolicLink(file)) {
                throw new IOException("Refusing to follow symbolic link: " + file);
            }
            opts.remove(LinkOption.NOFOLLOW_LINKS);
            return Files.newByteChannel(file, opts);
        }
    }

    /**
     * Iteratively resolves every path segment (including chained and dangling symlinks) under
     * {@code NOFOLLOW_LINKS} semantics, failing closed if any hop escapes {@code base} or loops.
     */
    static void verifyNoSymlinkEscape(Path base, Path resolved, String rawPath) {
        Path target = resolveConfinedTarget(base, resolved, rawPath, 0);
        if (!target.startsWith(base)) {
            throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
        }
    }

    static boolean isConfinedRegularFile(Path base, Path file, boolean confine) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(file) || !Files.isRegularFile(file)) return false;
            if (confine) {
                try {
                    verifyNoSymlinkEscape(base, file, file.toString());
                } catch (JiException e) {
                    return false;
                }
            }
        }
        return true;
    }

    static void walkWorkspace(Path base, Path root, boolean confine, PathMatcher matcher, FileVisitorAction onFile)
            throws IOException {
        IgnoreStack ignore = IgnoreStack.forWalk(base, root);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)
                        && (STRUCTURAL_IGNORED_DIRS.contains(dir.getFileName().toString())
                                || ignore.isIgnored(dir, true))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                ignore.enterDirectory(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (isConfinedRegularFile(base, file, confine) && !ignore.isIgnored(file, false)) {
                    Path rel = root.relativize(file);
                    if (matcher == null || matcher.matches(rel) || matcher.matches(rel.getFileName())) {
                        if (!onFile.accept(file, rel)) return FileVisitResult.TERMINATE;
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
                } catch (IOException e) {
                    throw new JiException(JiException.Code.TOOL, "Failed to inspect symlink: " + rawPath, e);
                }
                if (!linkTarget.startsWith(base)) {
                    throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
                }
                Path combined = linkTarget;
                for (int j = i + 1; j < count; j++) combined = combined.resolve(rel.getName(j));
                return resolveConfinedTarget(base, combined, rawPath, depth + 1);
            } else if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Path real = cur.toRealPath();
                    if (!real.startsWith(base)) {
                        throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
                    }
                    cur = real;
                } catch (IOException e) {
                    throw new JiException(JiException.Code.TOOL, "Failed to verify path: " + rawPath, e);
                }
            }
        }
        return cur;
    }

    /** Hierarchical {@code .gitignore} / {@code .ignore} matcher (ripgrep/fd semantics). */
    private static final class IgnoreStack {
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

        boolean isIgnored(Path path, boolean isDirectory) {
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
                            ? rule.regex().matcher(rel).matches()
                            : (rule.regex().matcher(name).matches()
                                    || rule.regex().matcher(rel).matches());
                    if (matched) ignored = !rule.negated();
                }
            }
            return ignored;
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
                for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    Rule r = parseRule(raw);
                    if (r != null) out.add(r);
                }
            } catch (IOException ignored) {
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
            return new Rule(negated, dirOnly, anchored, globToRegex(line));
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
                        if (cls.startsWith("!")) cls = "^" + cls.substring(1);
                        sb.append('[').append(cls).append(']');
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
            return Pattern.compile(sb.toString());
        }
    }
}
