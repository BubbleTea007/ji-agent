package io.github.bubbletea007.ji.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.BoundedRegex;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * Built-in, zero-reflection filesystem and shell tools.
 *
 * <p>File tools ({@code read}, {@code ls}, {@code find}, {@code grep}, {@code write}, {@code edit})
 * enforce workspace path confinement and symlink-escape checks when {@code confine=true}.
 * The {@code bash} tool executes commands in the workspace directory but is <strong>not
 * OS-sandboxed</strong>.
 */
public final class StandardTools {
    private static final int MAX_OUTPUT_CHARS = 50_000;
    private static final int MAX_EDIT_DIFF_CHARS = 4_000;
    private static final long MAX_GREP_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FIND_RESULTS = 500;
    private static final int MAX_GREP_HITS = 200;
    private static final Duration GREP_LINE_TIMEOUT = Duration.ofMillis(250);
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final Set<String> SENSITIVE_ENV_PREFIXES =
            Set.of("OPENAI_", "ANTHROPIC_", "GEMINI_", "GOOGLE_API_", "AWS_", "AZURE_", "GCP_");
    private static final Set<String> SENSITIVE_ENV_SUBSTRINGS =
            Set.of("API_KEY", "TOKEN", "SECRET", "PASSWORD", "PASSWD", "PRIVATE_KEY", "CREDENTIAL");

    private static final AgentTool.Metadata READ_ONLY_META =
            new AgentTool.Metadata(AgentTool.Annotations.READ_ONLY, AgentTool.Exposure.DIRECT, List.of());
    private static final AgentTool.Metadata WRITE_META = new AgentTool.Metadata(
            new AgentTool.Annotations(false, true, true, false), AgentTool.Exposure.DIRECT, List.of());
    private static final AgentTool.Metadata EDIT_META =
            new AgentTool.Metadata(AgentTool.Annotations.DESTRUCTIVE, AgentTool.Exposure.DIRECT, List.of());
    private static final AgentTool.Metadata BASH_META = new AgentTool.Metadata(
            new AgentTool.Annotations(false, true, false, true), AgentTool.Exposure.DIRECT, List.of());

    private static final Schema READ_SCHEMA = Schema.object()
            .required("path", Schema.string("Path to the file to read."))
            .optional("offset", Schema.integer("Optional 1-based starting line number."))
            .optional("limit", Schema.integer("Optional maximum number of lines to read."))
            .build();
    private static final Schema LS_SCHEMA = Schema.object()
            .optional("path", Schema.string("Optional directory path."))
            .build();
    private static final Schema FIND_SCHEMA = Schema.object()
            .optional("path", Schema.string("Optional root directory."))
            .optional("glob", Schema.string("Optional glob pattern (e.g. '**/*.java')."))
            .build();
    private static final Schema GREP_SCHEMA = Schema.object()
            .required("pattern", Schema.string("Java regular expression pattern."))
            .optional("path", Schema.string("Optional file or directory path."))
            .optional("glob", Schema.string("Optional glob pattern to filter files (e.g. '*.java' or '**/*.ts')."))
            .optional("contextLines", Schema.integer("Optional number of surrounding context lines (0..10)."))
            .build();
    private static final Schema WRITE_SCHEMA = Schema.object()
            .required("path", Schema.string("Target file path."))
            .required("content", Schema.string("UTF-8 content."))
            .build();
    private static final Schema EDIT_SCHEMA = Schema.object()
            .required("path", Schema.string("Target file path."))
            .required("oldText", Schema.string("Snippet to replace (must match uniquely)."))
            .required("newText", Schema.string("Replacement text."))
            .build();
    private static final Schema BASH_SCHEMA = Schema.object()
            .required("command", Schema.string("Shell command via /bin/sh -c."))
            .optional("timeoutSeconds", Schema.integer("Optional timeout in seconds (1..600, default 60)."))
            .build();

    private StandardTools() {}

    public static List<AgentTool<?>> all(Path workspace) {
        return all(workspace, true);
    }

    public static List<AgentTool<?>> all(Path workspace, boolean confine) {
        return all(workspace, confine, false, Set.of());
    }

    public static List<AgentTool<?>> all(
            Path workspace, boolean confine, boolean inheritFullBashEnv, Collection<String> bashEnvAllowlist) {
        List<AgentTool<?>> tools = new ArrayList<>(readOnly(workspace, confine));
        Set<String> allow = bashEnvAllowlist == null ? Set.of() : Set.copyOf(bashEnvAllowlist);
        WriteToolset writer = new WriteToolset(workspace, confine, inheritFullBashEnv, allow);
        tools.add(AgentTool.ofMap(
                        "write",
                        "Create or overwrite a UTF-8 text file.",
                        WRITE_SCHEMA,
                        (args, ctx) -> writer.write(strArg(args, "path"), strArg(args, "content")))
                .sequential()
                .withMetadata(WRITE_META));
        tools.add(AgentTool.ofMap(
                        "edit",
                        "Replace a unique text snippet inside a file (falls back to unique line-trimmed match) and return a unified diff.",
                        EDIT_SCHEMA,
                        (args, ctx) ->
                                writer.edit(strArg(args, "path"), strArg(args, "oldText"), strArg(args, "newText")))
                .sequential()
                .withMetadata(EDIT_META));
        tools.add(AgentTool.ofMap(
                        "bash",
                        "Execute an OS shell command in the workspace working directory (not OS-sandboxed).",
                        BASH_SCHEMA,
                        (args, ctx) -> writer.bash(strArg(args, "command"), intArg(args, "timeoutSeconds"), ctx))
                .sequential()
                .withMetadata(BASH_META));
        return List.copyOf(tools);
    }

    public static List<AgentTool<?>> readOnly(Path workspace) {
        return readOnly(workspace, true);
    }

    public static List<AgentTool<?>> readOnly(Path workspace, boolean confine) {
        ReadOnlyToolset reader = new ReadOnlyToolset(workspace, confine);
        return List.of(
                AgentTool.ofMap(
                                "read",
                                "Read text or image content of a file with optional 1-based line offset and limit.",
                                READ_SCHEMA,
                                (args, ctx) -> reader.read(
                                        strArg(args, "path"), intArg(args, "offset"), intArg(args, "limit")))
                        .withMetadata(READ_ONLY_META),
                AgentTool.ofMap(
                                "ls",
                                "List entries in a directory.",
                                LS_SCHEMA,
                                (args, ctx) -> reader.ls(optStrArg(args, "path")))
                        .withMetadata(READ_ONLY_META),
                AgentTool.ofMap(
                                "find",
                                "Find files under a directory matching an optional glob pattern.",
                                FIND_SCHEMA,
                                (args, ctx) -> reader.find(optStrArg(args, "path"), optStrArg(args, "glob")))
                        .withMetadata(READ_ONLY_META),
                AgentTool.ofMap(
                                "grep",
                                "Search UTF-8 text files for a regular expression with optional glob filter and context lines.",
                                GREP_SCHEMA,
                                (args, ctx) -> reader.grep(
                                        strArg(args, "pattern"),
                                        optStrArg(args, "path"),
                                        optStrArg(args, "glob"),
                                        intArg(args, "contextLines"),
                                        ctx.cancellation()))
                        .withMetadata(READ_ONLY_META));
    }

    private static String strArg(Map<String, Object> args, String key) {
        return args != null && args.get(key) instanceof String s ? s : null;
    }

    private static Optional<String> optStrArg(Map<String, Object> args, String key) {
        return Optional.ofNullable(strArg(args, key));
    }

    private static Optional<Integer> intArg(Map<String, Object> args, String key) {
        return args != null && args.get(key) instanceof Number n ? Optional.of(n.intValue()) : Optional.empty();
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

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        return text.substring(0, maxChars) + "\n... [truncated " + (text.length() - maxChars) + " chars]";
    }

    record ReadOnlyToolset(Path workspace, boolean confine) {
        ReadOnlyToolset {
            Objects.requireNonNull(workspace, "workspace");
        }

        public ToolResult read(String path, Optional<Integer> offset, Optional<Integer> limit) {
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            try {
                String imageMime = imageMimeType(file);
                if (imageMime != null) {
                    if (Files.size(file) > 10 * 1024 * 1024)
                        return ToolResult.error("Image exceeds 10MB limit: " + path);
                    byte[] raw = confine ? WorkspaceFs.readBytesNoFollow(file) : Files.readAllBytes(file);
                    String b64 = Base64.getEncoder().encodeToString(raw);
                    return new ToolResult(List.of(Content.image(b64, imageMime)), false, false, null, null);
                }
                int start = offset.map(v -> Math.max(0, v - 1)).orElse(0);
                int maxLines = limit.map(v -> Math.max(1, v)).orElse(2000);
                StringBuilder sb = new StringBuilder();
                int lineNo = 0;
                int taken = 0;
                try (var reader = confine
                        ? new BufferedReader(
                                new InputStreamReader(WorkspaceFs.newInputStreamNoFollow(file), StandardCharsets.UTF_8))
                        : Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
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

        public ToolResult ls(Optional<String> path) {
            Path dir = WorkspaceFs.resolve(workspace, path.orElse(null), confine);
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

        public ToolResult find(Optional<String> path, Optional<String> glob) {
            Path base = WorkspaceFs.realOrNormalized(workspace);
            Path root = WorkspaceFs.resolve(workspace, path.orElse(null), confine);
            if (!Files.exists(root)) return ToolResult.error("Path not found: " + path.orElse("."));
            PathMatcher matcher;
            try {
                matcher = compileGlob(root, glob.orElse(null));
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid glob pattern: " + e.getMessage());
            }
            List<String> matches = new ArrayList<>();
            try {
                WorkspaceFs.walkWorkspace(base, root, confine, matcher, (file, rel) -> {
                    matches.add(rel.toString().replace('\\', '/'));
                    return matches.size() < MAX_FIND_RESULTS;
                });
                Collections.sort(matches);
                return ToolResult.text(String.join("\n", matches));
            } catch (IOException e) {
                return ToolResult.error("Failed to search files: " + e.getMessage());
            }
        }

        public ToolResult grep(
                String pattern, Optional<String> path, Optional<String> glob, Optional<Integer> contextLines) {
            return grep(pattern, path, glob, contextLines, CancellationToken.none());
        }

        public ToolResult grep(
                String pattern,
                Optional<String> path,
                Optional<String> glob,
                Optional<Integer> contextLines,
                CancellationToken cancel) {
            if (pattern == null || pattern.isEmpty()) return ToolResult.error("pattern is required");
            Pattern regex;
            try {
                regex = BoundedRegex.compile(pattern);
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid regex pattern: " + e.getMessage());
            }
            Path base = WorkspaceFs.realOrNormalized(workspace);
            Path root = WorkspaceFs.resolve(workspace, path.orElse(null), confine);
            if (!Files.exists(root)) return ToolResult.error("Path not found: " + path.orElse("."));
            PathMatcher matcher;
            try {
                matcher = compileGlob(root, glob.orElse(null));
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid glob pattern: " + e.getMessage());
            }
            int ctx = contextLines.map(v -> Math.max(0, Math.min(10, v))).orElse(0);
            StringBuilder out = new StringBuilder();
            int[] hits = {0};
            try {
                if (Files.isRegularFile(root)) {
                    grepFile(root, root.getFileName().toString(), regex, ctx, out, hits, confine, cancel);
                } else {
                    WorkspaceFs.walkWorkspace(base, root, confine, matcher, (file, rel) -> {
                        if (hits[0] >= MAX_GREP_HITS || out.length() >= MAX_OUTPUT_CHARS) return false;
                        grepFile(file, rel.toString().replace('\\', '/'), regex, ctx, out, hits, confine, cancel);
                        return hits[0] < MAX_GREP_HITS && out.length() < MAX_OUTPUT_CHARS;
                    });
                }
                return ToolResult.text(truncate(out.toString(), MAX_OUTPUT_CHARS));
            } catch (BoundedRegex.RegexTimeoutException e) {
                return ToolResult.error("Regex search timed out (possible catastrophic backtracking)");
            } catch (IOException e) {
                return ToolResult.error("Grep failed: " + e.getMessage());
            }
        }

        private static PathMatcher compileGlob(Path root, String glob) {
            return (glob == null || glob.isBlank())
                    ? null
                    : root.getFileSystem().getPathMatcher("glob:" + glob);
        }

        private static void grepFile(
                Path file,
                String label,
                Pattern regex,
                int contextLines,
                StringBuilder out,
                int[] hits,
                boolean confine,
                CancellationToken cancel) {
            try {
                if (Files.size(file) > MAX_GREP_FILE_BYTES) return;
                List<String> lines = new ArrayList<>();
                try (var reader = confine
                        ? new BufferedReader(
                                new InputStreamReader(WorkspaceFs.newInputStreamNoFollow(file), StandardCharsets.UTF_8))
                        : Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    for (String line; (line = reader.readLine()) != null; ) {
                        if (line.indexOf('\0') >= 0) return;
                        lines.add(line);
                    }
                }
                if (contextLines == 0) {
                    for (int i = 0;
                            i < lines.size() && hits[0] < MAX_GREP_HITS && out.length() < MAX_OUTPUT_CHARS;
                            i++) {
                        String line = lines.get(i);
                        if (BoundedRegex.find(regex, line, GREP_LINE_TIMEOUT, cancel)) {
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
                    if (BoundedRegex.find(regex, lines.get(i), GREP_LINE_TIMEOUT, cancel)) matched.add(i);
                }
                if (matched.isEmpty()) return;
                Set<Integer> matchedSet = new HashSet<>(matched);
                hits[0] += matched.size();
                int lastPrinted = -1;
                for (int idx = 0; idx < matched.size() && out.length() < MAX_OUTPUT_CHARS; idx++) {
                    int m = matched.get(idx);
                    int start = Math.max(0, m - contextLines);
                    int end = Math.min(lines.size() - 1, m + contextLines);
                    if (lastPrinted >= 0 && start > lastPrinted + 1) out.append("--\n");
                    int from = Math.max(start, lastPrinted + 1);
                    for (int j = from; j <= end && out.length() < MAX_OUTPUT_CHARS; j++) {
                        char sep = matchedSet.contains(j) ? ':' : '-';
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

    record WriteToolset(Path workspace, boolean confine, boolean inheritFullBashEnv, Set<String> bashEnvAllowlist) {
        WriteToolset {
            Objects.requireNonNull(workspace, "workspace");
            bashEnvAllowlist = bashEnvAllowlist == null ? Set.of() : Set.copyOf(bashEnvAllowlist);
        }

        WriteToolset(Path workspace, boolean confine) {
            this(workspace, confine, false, Set.of());
        }

        public ToolResult write(String path, String content) {
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            try {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                String text = content == null ? "" : content;
                if (confine) {
                    WorkspaceFs.writeUtf8NoFollow(file, text);
                } else {
                    Files.writeString(file, text, StandardCharsets.UTF_8);
                }
                return ToolResult.text("Wrote " + text.length() + " chars to " + path);
            } catch (IOException e) {
                return ToolResult.error("Failed to write file: " + e.getMessage());
            }
        }

        public ToolResult edit(String path, String oldText, String newText) {
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            if (oldText == null || oldText.isEmpty()) return ToolResult.error("oldText must not be empty");
            try {
                String content =
                        confine ? WorkspaceFs.readUtf8NoFollow(file) : Files.readString(file, StandardCharsets.UTF_8);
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
                if (confine) {
                    WorkspaceFs.writeUtf8NoFollow(file, updated);
                } else {
                    Files.writeString(file, updated, StandardCharsets.UTF_8);
                }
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
                    if (foundIdx >= 0) return new int[] {-1, -1};
                    foundIdx = i;
                }
            }
            if (foundIdx < 0) return null;
            return new int[] {
                fileLines.get(foundIdx).start(),
                fileLines.get(foundIdx + oldLines.length - 1).end()
            };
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

        public ToolResult bash(String command, Optional<Integer> timeoutSeconds, AgentTool.Context ctx) {
            if (command == null || command.isBlank()) return ToolResult.error("command is required");
            ctx.cancellation().throwIfCancelled();
            int timeoutSec =
                    timeoutSeconds.map(v -> Math.max(1, Math.min(600, v))).orElse(60);
            Process proc = null;
            try {
                ProcessBuilder pb = IS_WINDOWS
                        ? new ProcessBuilder("cmd.exe", "/c", command)
                        : new ProcessBuilder("/bin/sh", "-c", command);
                if (!inheritFullBashEnv) {
                    scrubSensitiveEnv(pb.environment(), bashEnvAllowlist);
                }
                proc = pb.directory(workspace.toAbsolutePath().normalize().toFile())
                        .redirectErrorStream(true)
                        .start();
                Process started = proc;
                CompletableFuture<String> outputFuture = new CompletableFuture<>();
                Thread.ofVirtual()
                        .name("ji-bash-reader")
                        .start(() -> outputFuture.complete(readCappedStream(started, ctx)));
                try (CancellationToken.Subscription ignored =
                        ctx.cancellation().onCancel(() -> killProcessTree(started))) {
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

        static void scrubSensitiveEnv(Map<String, String> env, Set<String> allowlist) {
            Set<String> allowedUpper = new HashSet<>();
            if (allowlist != null) {
                for (String a : allowlist) {
                    if (a != null) allowedUpper.add(a.toUpperCase(Locale.ROOT));
                }
            }
            env.keySet().removeIf(name -> {
                if (name == null) return false;
                String upper = name.toUpperCase(Locale.ROOT);
                if (allowedUpper.contains(upper)) return false;
                for (String prefix : SENSITIVE_ENV_PREFIXES) {
                    if (upper.startsWith(prefix)) return true;
                }
                for (String sub : SENSITIVE_ENV_SUBSTRINGS) {
                    if (upper.contains(sub)) return true;
                }
                return false;
            });
        }
    }
}
