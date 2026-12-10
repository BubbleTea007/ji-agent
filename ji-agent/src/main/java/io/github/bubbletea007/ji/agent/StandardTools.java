package io.github.bubbletea007.ji.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.AgentTools;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.core.ToolResult;

/** Built-in workspace-confined filesystem and shell tools implemented via {@link Tool}-annotated methods. */
public final class StandardTools {
    private static final int MAX_OUTPUT_CHARS = 50_000;
    private static final int MAX_EDIT_DIFF_CHARS = 4_000;
    private static final long MAX_GREP_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FIND_RESULTS = 500;
    private static final int MAX_GREP_HITS = 200;
    private static final Set<String> STRUCTURAL_IGNORED_DIRS = Set.of(".git", ".ji");

    private StandardTools() {}

    public static List<AgentTool<?>> all(Path workspace) {
        return all(workspace, true);
    }

    public static List<AgentTool<?>> all(Path workspace, boolean confine) {
        List<AgentTool<?>> tools = new ArrayList<>(readOnly(workspace, confine));
        tools.addAll(AgentTools.from(new WriteToolset(workspace, confine)));
        return List.copyOf(tools);
    }

    public static List<AgentTool<?>> readOnly(Path workspace) {
        return readOnly(workspace, true);
    }

    public static List<AgentTool<?>> readOnly(Path workspace, boolean confine) {
        return AgentTools.from(new ReadOnlyToolset(workspace, confine));
    }

    public static AgentPlugin pluginAll(Path workspace) {
        return pluginAll(workspace, true);
    }

    public static AgentPlugin pluginAll(Path workspace, boolean confine) {
        return b -> b.tools(all(workspace, confine));
    }

    public static AgentPlugin pluginReadOnly(Path workspace) {
        return pluginReadOnly(workspace, true);
    }

    public static AgentPlugin pluginReadOnly(Path workspace, boolean confine) {
        return b -> b.tools(readOnly(workspace, confine));
    }

    private static Path resolve(Path workspace, String rawPath, boolean confineToWorkspace) {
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
            verifyNoSymlinkEscape(base, resolved, rawPath);
        }
        return resolved;
    }

    private static final int MAX_SYMLINK_DEPTH = 40;

    /**
     * Iteratively resolves every path segment (including chained and dangling symlinks) under
     * {@code NOFOLLOW_LINKS} semantics, failing closed if any hop escapes {@code base} or loops.
     */
    private static void verifyNoSymlinkEscape(Path base, Path resolved, String rawPath) {
        Path target = resolveConfinedTarget(base, resolved, rawPath, 0);
        if (!target.startsWith(base)) {
            throw new JiException(JiException.Code.TOOL, "Symlink escapes workspace root: " + rawPath);
        }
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
                for (int j = i + 1; j < count; j++) {
                    combined = combined.resolve(rel.getName(j));
                }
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

    private static Path realOrNormalized(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        try {
            return Files.exists(abs) ? abs.toRealPath() : abs;
        } catch (IOException e) {
            return abs;
        }
    }

    private static boolean isConfinedRegularFile(Path base, Path file, boolean confine) {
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

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        return text.substring(0, maxChars) + "\n... [truncated " + (text.length() - maxChars) + " chars]";
    }

    public record ReadOnlyToolset(Path workspace, boolean confine) {
        public ReadOnlyToolset {
            Objects.requireNonNull(workspace, "workspace");
        }

        @Tool(
                value = "Read text or image content of a file with optional 1-based line offset and limit.",
                readOnly = true,
                idempotent = true)
        public ToolResult read(
                @Description("Path to the file to read.") String path,
                @Description("Optional 1-based starting line number.") Optional<Integer> offset,
                @Description("Optional maximum number of lines to read.") Optional<Integer> limit) {
            Path file = resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            try {
                String imageMime = imageMimeType(file);
                if (imageMime != null) {
                    if (Files.size(file) > 10 * 1024 * 1024)
                        return ToolResult.error("Image exceeds 10MB limit: " + path);
                    String b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
                    return new ToolResult(List.of(Content.image(b64, imageMime)), false, false, null, null);
                }
                int start = offset.map(v -> Math.max(0, v - 1)).orElse(0);
                int maxLines = limit.map(v -> Math.max(1, v)).orElse(2000);
                StringBuilder sb = new StringBuilder();
                int lineNo = 0;
                int taken = 0;
                try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (lineNo >= start) {
                            if (taken >= maxLines || sb.length() > MAX_OUTPUT_CHARS) break;
                            sb.append(lineNo + 1).append(": ").append(line).append('\n');
                            taken++;
                        }
                        lineNo++;
                    }
                }
                return ToolResult.text(truncate(sb.toString(), MAX_OUTPUT_CHARS));
            } catch (IOException e) {
                return ToolResult.error("Failed to read file: " + e.getMessage());
            }
        }

        private static String imageMimeType(Path file) {
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".png")) return "image/png";
            if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
            if (name.endsWith(".gif")) return "image/gif";
            if (name.endsWith(".webp")) return "image/webp";
            return null;
        }

        @Tool(value = "List entries in a directory.", readOnly = true, idempotent = true)
        public ToolResult ls(@Description("Optional directory path.") Optional<String> path) {
            Path dir = resolve(workspace, path.orElse(null), confine);
            if (!Files.isDirectory(dir)) return ToolResult.error("Not a directory: " + path.orElse("."));
            try (Stream<Path> entries = Files.list(dir)) {
                var names = entries.sorted()
                        .map(p -> p.getFileName() + (Files.isDirectory(p) ? "/" : ""))
                        .toList();
                return ToolResult.text(String.join("\n", names));
            } catch (IOException | UncheckedIOException e) {
                return ToolResult.error("Failed to list directory: " + e.getMessage());
            }
        }

        @Tool(
                value = "Find files under a directory matching an optional glob pattern.",
                readOnly = true,
                idempotent = true)
        public ToolResult find(
                @Description("Optional root directory.") Optional<String> path,
                @Description("Optional glob pattern (e.g. '**/*.java').") Optional<String> glob) {
            Path base = realOrNormalized(workspace);
            Path root = resolve(workspace, path.orElse(null), confine);
            if (!Files.exists(root)) return ToolResult.error("Path not found: " + path.orElse("."));
            String g = glob.orElse(null);
            final java.nio.file.PathMatcher matcher;
            try {
                matcher =
                        (g == null || g.isBlank()) ? null : root.getFileSystem().getPathMatcher("glob:" + g);
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid glob pattern: " + e.getMessage());
            }
            List<String> matches = new ArrayList<>();
            IgnoreStack ignore = IgnoreStack.forWalk(base, root);
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(root)
                                && (STRUCTURAL_IGNORED_DIRS.contains(
                                                dir.getFileName().toString())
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
                                matches.add(rel.toString());
                                if (matches.size() >= MAX_FIND_RESULTS) return FileVisitResult.TERMINATE;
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
                Collections.sort(matches);
                return ToolResult.text(String.join("\n", matches));
            } catch (IOException e) {
                return ToolResult.error("Failed to search files: " + e.getMessage());
            }
        }

        @Tool(
                value = "Search UTF-8 text files for a regular expression with optional glob filter and context lines.",
                readOnly = true,
                idempotent = true)
        public ToolResult grep(
                @Description("Java regular expression pattern.") String pattern,
                @Description("Optional file or directory path.") Optional<String> path,
                @Description("Optional glob pattern to filter files (e.g. '*.java' or '**/*.ts').")
                        Optional<String> glob,
                @Description("Optional number of surrounding context lines (0..10).") Optional<Integer> contextLines) {
            if (pattern == null || pattern.isEmpty()) return ToolResult.error("pattern is required");
            Pattern regex;
            try {
                regex = Pattern.compile(pattern);
            } catch (PatternSyntaxException e) {
                return ToolResult.error("Invalid regex pattern: " + e.getMessage());
            }
            Path base = realOrNormalized(workspace);
            Path root = resolve(workspace, path.orElse(null), confine);
            if (!Files.exists(root)) return ToolResult.error("Path not found: " + path.orElse("."));
            String g = glob.orElse(null);
            final java.nio.file.PathMatcher matcher;
            try {
                matcher =
                        (g == null || g.isBlank()) ? null : root.getFileSystem().getPathMatcher("glob:" + g);
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid glob pattern: " + e.getMessage());
            }
            int ctx = contextLines.map(v -> Math.max(0, Math.min(10, v))).orElse(0);
            StringBuilder out = new StringBuilder();
            int[] hits = {0};
            try {
                if (Files.isRegularFile(root)) {
                    grepFile(root, root.getFileName().toString(), regex, ctx, out, hits);
                } else {
                    IgnoreStack ignore = IgnoreStack.forWalk(base, root);
                    Files.walkFileTree(root, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(root)
                                    && (STRUCTURAL_IGNORED_DIRS.contains(
                                                    dir.getFileName().toString())
                                            || ignore.isIgnored(dir, true))) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            ignore.enterDirectory(dir);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (hits[0] >= MAX_GREP_HITS || out.length() >= MAX_OUTPUT_CHARS) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (isConfinedRegularFile(base, file, confine) && !ignore.isIgnored(file, false)) {
                                Path rel = root.relativize(file);
                                if (matcher == null || matcher.matches(rel) || matcher.matches(rel.getFileName())) {
                                    grepFile(file, rel.toString(), regex, ctx, out, hits);
                                }
                            }
                            return hits[0] >= MAX_GREP_HITS ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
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
                return ToolResult.text(truncate(out.toString(), MAX_OUTPUT_CHARS));
            } catch (IOException e) {
                return ToolResult.error("Grep failed: " + e.getMessage());
            }
        }

        private static void grepFile(
                Path file, String label, Pattern regex, int contextLines, StringBuilder out, int[] hits) {
            try {
                if (Files.size(file) > MAX_GREP_FILE_BYTES) return;
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (String line : lines) {
                    if (line.indexOf('\0') >= 0) return;
                }
                if (contextLines == 0) {
                    for (int i = 0;
                            i < lines.size() && hits[0] < MAX_GREP_HITS && out.length() < MAX_OUTPUT_CHARS;
                            i++) {
                        String line = lines.get(i);
                        if (regex.matcher(line).find()) {
                            out.append(label)
                                    .append(':')
                                    .append(i + 1)
                                    .append(':')
                                    .append(line)
                                    .append('\n');
                            hits[0]++;
                        }
                    }
                    return;
                }
                List<Integer> matched = new ArrayList<>();
                for (int i = 0; i < lines.size() && hits[0] + matched.size() < MAX_GREP_HITS; i++) {
                    if (regex.matcher(lines.get(i)).find()) matched.add(i);
                }
                if (matched.isEmpty()) return;
                Set<Integer> matchedSet = new HashSet<>(matched);
                hits[0] += matched.size();
                int lastPrinted = -1;
                for (int idx = 0; idx < matched.size() && out.length() < MAX_OUTPUT_CHARS; idx++) {
                    int m = matched.get(idx);
                    int start = Math.max(0, m - contextLines);
                    int end = Math.min(lines.size() - 1, m + contextLines);
                    if (lastPrinted >= 0 && start > lastPrinted + 1) {
                        out.append("--\n");
                    }
                    int from = Math.max(start, lastPrinted + 1);
                    for (int j = from; j <= end && out.length() < MAX_OUTPUT_CHARS; j++) {
                        boolean isMatch = matchedSet.contains(j);
                        char sep = isMatch ? ':' : '-';
                        out.append(label)
                                .append(sep)
                                .append(j + 1)
                                .append(sep)
                                .append(lines.get(j))
                                .append('\n');
                    }
                    lastPrinted = Math.max(lastPrinted, end);
                }
            } catch (IOException ignored) {
            }
        }
    }

    public record WriteToolset(Path workspace, boolean confine) {
        public WriteToolset {
            Objects.requireNonNull(workspace, "workspace");
        }

        @Tool(
                value = "Create or overwrite a UTF-8 text file.",
                sequential = true,
                destructive = true,
                idempotent = true)
        public ToolResult write(
                @Description("Target file path.") String path, @Description("UTF-8 content.") String content) {
            Path file = resolve(workspace, path, confine);
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                String text = content == null ? "" : content;
                Files.writeString(file, text, StandardCharsets.UTF_8);
                return ToolResult.text("Wrote " + text.length() + " chars to " + path);
            } catch (IOException e) {
                return ToolResult.error("Failed to write file: " + e.getMessage());
            }
        }

        @Tool(
                value =
                        "Replace a unique text snippet inside a file (falls back to unique line-trimmed match) and return a unified diff.",
                sequential = true,
                destructive = true)
        public ToolResult edit(
                @Description("Target file path.") String path,
                @Description("Snippet to replace (must match uniquely).") String oldText,
                @Description("Replacement text.") String newText) {
            Path file = resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            if (oldText == null || oldText.isEmpty()) return ToolResult.error("oldText must not be empty");
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                String replacement = newText == null ? "" : newText;
                int start = content.indexOf(oldText);
                int end;
                if (start >= 0) {
                    if (content.indexOf(oldText, start + oldText.length()) >= 0) {
                        return ToolResult.error("oldText appears multiple times; provide more context");
                    }
                    end = start + oldText.length();
                } else {
                    int[] span = findUniqueTrimmedLineSpan(content, oldText);
                    if (span == null) return ToolResult.error("oldText not found in " + path);
                    if (span[0] < 0) return ToolResult.error("oldText appears multiple times; provide more context");
                    start = span[0];
                    end = span[1];
                }
                if (content.contains("\r\n") && !replacement.contains("\r\n")) {
                    replacement = replacement.replace("\n", "\r\n");
                }
                String matchedSlice = content.substring(start, end);
                String updated = content.substring(0, start) + replacement + content.substring(end);
                Files.writeString(file, updated, StandardCharsets.UTF_8);
                return ToolResult.text(formatEditDiff(path, content, start, matchedSlice, replacement));
            } catch (IOException e) {
                return ToolResult.error("Failed to edit file: " + e.getMessage());
            }
        }

        private record LineSpan(int start, int end, String trimmed) {}

        private static int[] findUniqueTrimmedLineSpan(String content, String oldText) {
            List<LineSpan> fileLines = splitLineSpans(content);
            String normOld = oldText.replace("\r\n", "\n");
            if (normOld.endsWith("\n")) normOld = normOld.substring(0, normOld.length() - 1);
            String[] oldLines = normOld.split("\n", -1);
            if (oldLines.length == 0 || oldLines.length > fileLines.size()) return null;
            int foundIdx = -1;
            for (int i = 0; i <= fileLines.size() - oldLines.length; i++) {
                boolean match = true;
                for (int j = 0; j < oldLines.length; j++) {
                    if (!fileLines.get(i + j).trimmed().equals(oldLines[j].trim())) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    if (foundIdx >= 0) return new int[] {-1, -1}; // ambiguous multiple matches
                    foundIdx = i;
                }
            }
            if (foundIdx < 0) return null;
            int spanStart = fileLines.get(foundIdx).start();
            int spanEnd = fileLines.get(foundIdx + oldLines.length - 1).end();
            return new int[] {spanStart, spanEnd};
        }

        private static List<LineSpan> splitLineSpans(String text) {
            List<LineSpan> spans = new ArrayList<>();
            int len = text.length();
            int lineStart = 0;
            for (int i = 0; i < len; i++) {
                if (text.charAt(i) == '\n') {
                    int lineEnd = (i > lineStart && text.charAt(i - 1) == '\r') ? i - 1 : i;
                    spans.add(new LineSpan(
                            lineStart,
                            lineEnd,
                            text.substring(lineStart, lineEnd).trim()));
                    lineStart = i + 1;
                }
            }
            if (lineStart <= len) {
                spans.add(new LineSpan(
                        lineStart, len, text.substring(lineStart, len).trim()));
            }
            return spans;
        }

        private static String formatEditDiff(
                String path, String original, int startOffset, String removed, String added) {
            int startLine = 1;
            for (int i = 0; i < startOffset; i++) {
                if (original.charAt(i) == '\n') startLine++;
            }
            String[] oldLines = removed.replace("\r\n", "\n").split("\n", -1);
            String[] newLines = added.isEmpty()
                    ? new String[0]
                    : added.replace("\r\n", "\n").split("\n", -1);
            StringBuilder sb = new StringBuilder();
            sb.append("Edited ").append(path).append('\n');
            sb.append("@@ -")
                    .append(startLine)
                    .append(',')
                    .append(oldLines.length)
                    .append(" +")
                    .append(startLine)
                    .append(',')
                    .append(newLines.length)
                    .append(" @@\n");
            for (String l : oldLines) sb.append('-').append(l).append('\n');
            for (String l : newLines) sb.append('+').append(l).append('\n');
            return truncate(sb.toString().stripTrailing(), MAX_EDIT_DIFF_CHARS);
        }

        @Tool(
                value = "Execute an OS shell command in the workspace working directory (not OS-sandboxed).",
                sequential = true,
                destructive = true,
                openWorld = true)
        public ToolResult bash(
                @Description("Shell command via /bin/sh -c.") String command,
                @Description("Optional timeout in seconds (1..600, default 60).") Optional<Integer> timeoutSeconds,
                AgentTool.Context ctx) {
            if (command == null || command.isBlank()) return ToolResult.error("command is required");
            ctx.cancellation().throwIfCancelled();
            int timeoutSec =
                    timeoutSeconds.map(v -> Math.max(1, Math.min(600, v))).orElse(60);
            Process proc = null;
            try {
                proc = new ProcessBuilder("/bin/sh", "-c", command)
                        .directory(workspace.toAbsolutePath().normalize().toFile())
                        .redirectErrorStream(true)
                        .start();
                Process started = proc;
                Runnable killer = () -> killProcessTree(started);
                ctx.cancellation().onCancel(killer);
                CompletableFuture<String> outputFuture = new CompletableFuture<>();
                Thread.ofVirtual()
                        .name("ji-bash-reader")
                        .start(() -> outputFuture.complete(readCappedStream(started, ctx)));
                try {
                    boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
                    if (ctx.cancellation().isCancelled()) {
                        killProcessTree(proc);
                        ctx.cancellation().throwIfCancelled();
                    }
                    if (!finished) {
                        killProcessTree(proc);
                        String partial = outputFuture
                                .completeOnTimeout("", 1, TimeUnit.SECONDS)
                                .join();
                        return ToolResult.error("Command timed out after " + timeoutSec + "s\n" + partial);
                    }
                    String output = outputFuture
                            .completeOnTimeout("", 2, TimeUnit.SECONDS)
                            .join();
                    return proc.exitValue() != 0
                            ? ToolResult.error("Exit code " + proc.exitValue() + "\n" + output)
                            : ToolResult.text(output);
                } finally {
                    ctx.cancellation().removeListener(killer);
                }
            } catch (InterruptedException e) {
                if (proc != null) killProcessTree(proc);
                Thread.currentThread().interrupt();
                return ToolResult.error("Command interrupted");
            } catch (IOException e) {
                return ToolResult.error("Failed to execute command: " + e.getMessage());
            }
        }

        private static String readCappedStream(Process proc, AgentTool.Context ctx) {
            StringBuilder buf = new StringBuilder();
            long droppedChars = 0;
            try (var reader = new java.io.InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8)) {
                char[] chunk = new char[4096];
                int n;
                while ((n = reader.read(chunk)) != -1) {
                    int remaining = MAX_OUTPUT_CHARS - buf.length();
                    if (remaining > 0) {
                        int take = Math.min(remaining, n);
                        ctx.emitProgress(new String(chunk, 0, take));
                        buf.append(chunk, 0, take);
                        droppedChars += (n - take);
                    } else {
                        droppedChars += n;
                    }
                }
            } catch (IOException ignored) {
            }
            if (droppedChars > 0)
                buf.append("\n... [truncated ").append(droppedChars).append(" chars]");
            return buf.toString();
        }

        private static void killProcessTree(Process proc) {
            try {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            proc.destroyForcibly();
        }
    }

    /**
     * Hierarchical {@code .gitignore} / {@code .ignore} matcher (ripgrep/fd semantics): loads
     * ancestor rules from workspace root down to the walk root, then pushes/pops nested directory
     * rules during traversal with full support for dir-only ({@code /}), anchored, glob
     * ({@code *}/{@code **}/{@code ?}), and negation ({@code !}) patterns.
     */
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
