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
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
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
    private static final long MAX_GREP_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FIND_RESULTS = 500;
    private static final int MAX_GREP_HITS = 200;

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
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(root) && ".git".equals(dir.getFileName().toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (isConfinedRegularFile(base, file, confine)) {
                            Path rel = root.relativize(file);
                            if (matcher == null || matcher.matches(rel) || matcher.matches(rel.getFileName())) {
                                matches.add(rel.toString());
                                if (matches.size() >= MAX_FIND_RESULTS) return FileVisitResult.TERMINATE;
                            }
                        }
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

        @Tool(value = "Search UTF-8 text files for a regular expression.", readOnly = true, idempotent = true)
        public ToolResult grep(
                @Description("Java regular expression pattern.") String pattern,
                @Description("Optional file or directory path.") Optional<String> path) {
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
            StringBuilder out = new StringBuilder();
            int[] hits = {0};
            try {
                if (Files.isRegularFile(root)) {
                    grepFile(root, root.getFileName().toString(), regex, out, hits);
                } else {
                    Files.walkFileTree(root, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (!dir.equals(root)
                                    && ".git".equals(dir.getFileName().toString())) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (hits[0] >= MAX_GREP_HITS || out.length() >= MAX_OUTPUT_CHARS) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (isConfinedRegularFile(base, file, confine)) {
                                grepFile(file, root.relativize(file).toString(), regex, out, hits);
                            }
                            return hits[0] >= MAX_GREP_HITS ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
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

        private static void grepFile(Path file, String label, Pattern regex, StringBuilder out, int[] hits) {
            try {
                if (Files.size(file) > MAX_GREP_FILE_BYTES) return;
                try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    int lineNo = 0;
                    while ((line = reader.readLine()) != null
                            && hits[0] < MAX_GREP_HITS
                            && out.length() < MAX_OUTPUT_CHARS) {
                        lineNo++;
                        if (line.indexOf('\0') >= 0) return;
                        if (regex.matcher(line).find()) {
                            out.append(label)
                                    .append(':')
                                    .append(lineNo)
                                    .append(':')
                                    .append(line)
                                    .append('\n');
                            hits[0]++;
                        }
                    }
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

        @Tool(value = "Replace a unique exact text snippet inside a file.", sequential = true, destructive = true)
        public ToolResult edit(
                @Description("Target file path.") String path,
                @Description("Exact snippet to replace (must occur once).") String oldText,
                @Description("Replacement text.") String newText) {
            Path file = resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            if (oldText == null || oldText.isEmpty()) return ToolResult.error("oldText must not be empty");
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                int first = content.indexOf(oldText);
                if (first < 0) return ToolResult.error("oldText not found in " + path);
                if (content.indexOf(oldText, first + oldText.length()) >= 0) {
                    return ToolResult.error("oldText appears multiple times; provide more context");
                }
                Files.writeString(
                        file,
                        content.substring(0, first)
                                + (newText == null ? "" : newText)
                                + content.substring(first + oldText.length()),
                        StandardCharsets.UTF_8);
                return ToolResult.text("Edited " + path);
            } catch (IOException e) {
                return ToolResult.error("Failed to edit file: " + e.getMessage());
            }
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
}
