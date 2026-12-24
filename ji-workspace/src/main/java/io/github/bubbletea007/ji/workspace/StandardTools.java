package io.github.bubbletea007.ji.workspace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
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
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.BoundedRegex;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * Built-in, zero-reflection filesystem and shell tools.
 *
 * <p>File tools ({@code read}, {@code ls}, {@code find}, {@code grep}, {@code write}, {@code edit})
 * enforce workspace path confinement and symlink-escape checks when {@code confine=true}.
 *
 * <p><b>Security boundary:</b> {@code confine=true} constrains <strong>file tools only</strong>. The
 * {@code bash} tool delegates to a {@link CommandRunner}; the default {@link CommandRunner#host()}
 * runs commands as the current user with no OS isolation (no chroot, namespaces, or seccomp), and
 * environment scrubbing is a best-effort denylist rather than a security boundary. See
 * {@code docs/reference/security-model.md} before enabling {@link #all(Path, boolean)} in production.
 */
public final class StandardTools {
    private static final int MAX_OUTPUT_CHARS = HostCommandRunner.MAX_OUTPUT_CHARS;
    private static final int MAX_EDIT_DIFF_CHARS = 4_000;
    private static final long MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final long MAX_EDIT_FILE_BYTES = 10 * 1024 * 1024;
    private static final long MAX_GREP_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_FIND_RESULTS = 500;
    private static final int MAX_GREP_HITS = 200;
    private static final Duration GREP_LINE_TIMEOUT = Duration.ofMillis(250);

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
            .optional(
                    "timeoutSeconds",
                    Schema.integer(
                            "Optional timeout in seconds. Explicit values are at least 1s before the policy cap; omitted uses SandboxPolicy.maxDuration(). The policy cap wins, including when it is below 1s."))
            .build();

    private StandardTools() {}

    public static List<AgentTool<?>> all(Path workspace) {
        return all(workspace, true);
    }

    public static List<AgentTool<?>> all(Path workspace, boolean confine) {
        return all(workspace, confine, CommandRunner.host(), SandboxPolicy.host());
    }

    /**
     * Composes the full toolset with explicit runner and sandbox policy. The policy is the single
     * source of truth for environment inheritance and allowlisting; use
     * {@link SandboxPolicy#withEnvironment(boolean, Collection)} to configure it.
     */
    public static List<AgentTool<?>> all(
            Path workspace, boolean confine, CommandRunner commandRunner, SandboxPolicy sandboxPolicy) {
        List<AgentTool<?>> tools = new ArrayList<>(readOnly(workspace, confine));
        WriteToolset writer = new WriteToolset(workspace, confine, sandboxPolicy, commandRunner);
        tools.add(AgentTool.ofMap(
                        "write",
                        "Create or overwrite a UTF-8 text file.",
                        WRITE_SCHEMA,
                        (args, ctx) -> writer.write(strArg(args, "path"), strArg(args, "content"), ctx.cancellation()))
                .sequential()
                .withMetadata(WRITE_META));
        tools.add(AgentTool.ofMap(
                        "edit",
                        "Replace a unique text snippet inside a file (falls back to unique line-trimmed match) and return a unified diff.",
                        EDIT_SCHEMA,
                        (args, ctx) -> writer.edit(
                                strArg(args, "path"),
                                strArg(args, "oldText"),
                                strArg(args, "newText"),
                                ctx.cancellation()))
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
                                        strArg(args, "path"),
                                        intArg(args, "offset"),
                                        intArg(args, "limit"),
                                        ctx.cancellation()))
                        .withMetadata(READ_ONLY_META),
                AgentTool.ofMap(
                                "ls",
                                "List entries in a directory.",
                                LS_SCHEMA,
                                (args, ctx) -> reader.ls(optStrArg(args, "path"), ctx.cancellation()))
                        .withMetadata(READ_ONLY_META),
                AgentTool.ofMap(
                                "find",
                                "Find files under a directory matching an optional glob pattern.",
                                FIND_SCHEMA,
                                (args, ctx) -> reader.find(
                                        optStrArg(args, "path"), optStrArg(args, "glob"), ctx.cancellation()))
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
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "\n... [truncated " + (text.length() - end) + " chars]";
    }

    record ReadOnlyToolset(Path workspace, boolean confine) {
        ReadOnlyToolset {
            Objects.requireNonNull(workspace, "workspace");
        }

        public ToolResult read(String path, Optional<Integer> offset, Optional<Integer> limit) {
            return read(path, offset, limit, CancellationToken.none());
        }

        public ToolResult read(
                String path, Optional<Integer> offset, Optional<Integer> limit, CancellationToken cancel) {
            CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
            effectiveCancel.throwIfCancelled();
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            try {
                String imageMime = imageMimeType(file);
                if (imageMime != null) {
                    byte[] raw = confine
                            ? WorkspaceFs.readBytesNoFollowBounded(file, MAX_IMAGE_BYTES)
                            : (Files.size(file) > MAX_IMAGE_BYTES ? null : Files.readAllBytes(file));
                    if (raw == null) return ToolResult.error("Image exceeds 10MB limit: " + path);
                    String b64 = Base64.getEncoder().encodeToString(raw);
                    return ToolResult.of(List.of(Content.image(b64, imageMime)));
                }
                // Binary file probe (first 8 KiB) before line-based reading.
                try (java.io.InputStream probeIn =
                        confine ? WorkspaceFs.newInputStreamNoFollow(file) : Files.newInputStream(file)) {
                    byte[] probe = probeIn.readNBytes(8192);
                    for (byte b : probe) {
                        if (b == 0) {
                            return ToolResult.error("Binary file cannot be read as UTF-8 text: " + path);
                        }
                    }
                }
                int start = offset.map(v -> Math.max(0, v - 1)).orElse(0);
                int maxLines = limit.map(v -> Math.max(1, v)).orElse(2000);
                StringBuilder sb = new StringBuilder();
                int lineNo = 0;
                int taken = 0;
                boolean truncatedByLines = false;
                boolean truncatedByChars = false;
                int maxLineChars = MAX_OUTPUT_CHARS + 16;
                try (var reader = confine
                        ? new BufferedReader(
                                new InputStreamReader(WorkspaceFs.newInputStreamNoFollow(file), StandardCharsets.UTF_8))
                        : Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    while (true) {
                        if ((lineNo & 255) == 0) effectiveCancel.throwIfCancelled();
                        String line = readBoundedLine(reader, maxLineChars);
                        if (line == null) break;
                        if (lineNo >= start) {
                            if (taken >= maxLines) {
                                truncatedByLines = true;
                                break;
                            }
                            if (sb.length() > MAX_OUTPUT_CHARS) {
                                truncatedByChars = true;
                                break;
                            }
                            sb.append(lineNo + 1).append(": ").append(line).append('\n');
                            taken++;
                        }
                        lineNo++;
                    }
                }
                String result = truncate(sb.toString(), MAX_OUTPUT_CHARS);
                if (truncatedByLines && !truncatedByChars && sb.length() <= MAX_OUTPUT_CHARS) {
                    result = result + "... [truncated at " + maxLines + " lines; continue with offset="
                            + (start + taken + 1) + "]";
                }
                return ToolResult.text(result);
            } catch (IOException e) {
                return ToolResult.error("Failed to read file: " + e.getMessage());
            }
        }

        private static String readBoundedLine(BufferedReader reader, int maxChars) throws IOException {
            StringBuilder line = new StringBuilder();
            boolean sawAny = false;
            int c;
            while ((c = reader.read()) != -1) {
                sawAny = true;
                if (c == '\n') break;
                if (c == '\r') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next != '\n' && next != -1) reader.reset();
                    break;
                }
                if (line.length() < maxChars) {
                    line.append((char) c);
                }
            }
            return sawAny ? line.toString() : null;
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
            return ls(path, CancellationToken.none());
        }

        public ToolResult ls(Optional<String> path, CancellationToken cancel) {
            if (cancel != null) cancel.throwIfCancelled();
            Path dir = WorkspaceFs.resolve(workspace, path.orElse(null), confine);
            if (!Files.isDirectory(dir)) return ToolResult.error("Not a directory: " + path.orElse("."));
            try (Stream<Path> entries = Files.list(dir)) {
                var names = entries.sorted()
                        .map(p -> p.getFileName()
                                + ((confine
                                                ? Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                                                : Files.isDirectory(p))
                                        ? "/"
                                        : ""))
                        .toList();
                return ToolResult.text(String.join("\n", names));
            } catch (IOException | UncheckedIOException e) {
                return ToolResult.error("Failed to list directory: " + e.getMessage());
            }
        }

        public ToolResult find(Optional<String> path, Optional<String> glob) {
            return find(path, glob, CancellationToken.none());
        }

        public ToolResult find(Optional<String> path, Optional<String> glob, CancellationToken cancel) {
            CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
            effectiveCancel.throwIfCancelled();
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
            boolean[] truncated = {false};
            try {
                if (Files.isRegularFile(root)) {
                    String name =
                            root.getFileName() != null ? root.getFileName().toString() : root.toString();
                    if (matcher == null || matcher.matches(root.getFileName())) {
                        return ToolResult.text(name);
                    }
                    return ToolResult.text("");
                }
                WorkspaceFs.walkWorkspace(base, root, confine, matcher, effectiveCancel, (file, rel) -> {
                    matches.add(rel.toString().replace('\\', '/'));
                    return true;
                });
                Collections.sort(matches);
                List<String> output = matches;
                if (matches.size() > MAX_FIND_RESULTS) {
                    output = matches.subList(0, MAX_FIND_RESULTS);
                    truncated[0] = true;
                }
                String joined = String.join("\n", output);
                if (truncated[0]) {
                    joined = joined + "\n... [truncated at " + MAX_FIND_RESULTS + " results]";
                }
                return ToolResult.text(joined);
            } catch (IOException e) {
                return ToolResult.error("Failed to search files: " + e.getMessage());
            }
        }

        public ToolResult grep(
                String pattern,
                Optional<String> path,
                Optional<String> glob,
                Optional<Integer> contextLines,
                CancellationToken cancel) {
            CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
            effectiveCancel.throwIfCancelled();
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
            boolean[] hitCap = {false};
            try {
                if (Files.isRegularFile(root)) {
                    Path fileName = root.getFileName();
                    if (matcher == null || (fileName != null && matcher.matches(fileName))) {
                        grepFileStrict(
                                root,
                                fileName != null ? fileName.toString() : root.toString(),
                                regex,
                                ctx,
                                out,
                                hits,
                                hitCap,
                                confine,
                                effectiveCancel);
                    }
                } else {
                    WorkspaceFs.walkWorkspace(base, root, confine, matcher, effectiveCancel, (file, rel) -> {
                        if (hits[0] >= MAX_GREP_HITS || out.length() >= MAX_OUTPUT_CHARS) {
                            if (hits[0] >= MAX_GREP_HITS) hitCap[0] = true;
                            return false;
                        }
                        grepFile(
                                file,
                                rel.toString().replace('\\', '/'),
                                regex,
                                ctx,
                                out,
                                hits,
                                hitCap,
                                confine,
                                effectiveCancel);
                        return hits[0] < MAX_GREP_HITS && out.length() < MAX_OUTPUT_CHARS;
                    });
                }
                String text = truncate(out.toString(), MAX_OUTPUT_CHARS);
                if (hitCap[0] && out.length() <= MAX_OUTPUT_CHARS) {
                    text = text + (text.endsWith("\n") ? "" : "\n") + "... [truncated at " + MAX_GREP_HITS
                            + " matches]";
                }
                return ToolResult.text(text);
            } catch (JiException e) {
                if (e.code() == JiException.Code.TIMEOUT) {
                    return ToolResult.error("Regex search timed out (possible catastrophic backtracking)");
                }
                throw e;
            } catch (IOException e) {
                return ToolResult.error("Grep failed: " + e.getMessage());
            }
        }

        private static PathMatcher compileGlob(Path root, String glob) {
            if (glob == null || glob.isBlank()) return null;
            if (glob.startsWith("**/")) {
                PathMatcher full = root.getFileSystem().getPathMatcher("glob:" + glob);
                PathMatcher direct = root.getFileSystem().getPathMatcher("glob:" + glob.substring(3));
                return p -> full.matches(p) || direct.matches(p);
            }
            return root.getFileSystem().getPathMatcher("glob:" + glob);
        }

        private static void grepFile(
                Path file,
                String label,
                Pattern regex,
                int contextLines,
                StringBuilder out,
                int[] hits,
                boolean[] hitCap,
                boolean confine,
                CancellationToken cancel) {
            try {
                grepFileStrict(file, label, regex, contextLines, out, hits, hitCap, confine, cancel);
            } catch (IOException ignored) {
                // Skip unreadable files during recursive workspace walk.
            }
        }

        private static void grepFileStrict(
                Path file,
                String label,
                Pattern regex,
                int contextLines,
                StringBuilder out,
                int[] hits,
                boolean[] hitCap,
                boolean confine,
                CancellationToken cancel)
                throws IOException {
            if (Files.size(file) > MAX_GREP_FILE_BYTES) return;
            List<String> lines = new ArrayList<>();
            try (var reader = confine
                    ? new BufferedReader(
                            new InputStreamReader(WorkspaceFs.newInputStreamNoFollow(file), StandardCharsets.UTF_8))
                    : Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    if ((lines.size() & 255) == 0) cancel.throwIfCancelled();
                    if (line.indexOf('\0') >= 0) return;
                    lines.add(line);
                }
            }
            if (contextLines == 0) {
                for (int i = 0; i < lines.size() && out.length() < MAX_OUTPUT_CHARS; i++) {
                    String line = lines.get(i);
                    if (BoundedRegex.find(regex, line, GREP_LINE_TIMEOUT, cancel)) {
                        if (hits[0] >= MAX_GREP_HITS) {
                            hitCap[0] = true;
                            return;
                        }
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
            for (int i = 0; i < lines.size(); i++) {
                if (BoundedRegex.find(regex, lines.get(i), GREP_LINE_TIMEOUT, cancel)) {
                    if (hits[0] + matched.size() >= MAX_GREP_HITS) {
                        hitCap[0] = true;
                        break;
                    }
                    matched.add(i);
                }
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
        }
    }

    record WriteToolset(Path workspace, boolean confine, SandboxPolicy sandboxPolicy, CommandRunner commandRunner) {
        WriteToolset {
            Objects.requireNonNull(workspace, "workspace");
            sandboxPolicy = sandboxPolicy == null ? SandboxPolicy.host() : sandboxPolicy;
            commandRunner = commandRunner == null ? CommandRunner.host() : commandRunner;
            SandboxPolicy.validate(sandboxPolicy, commandRunner.capabilities());
        }

        WriteToolset(Path workspace, boolean confine) {
            this(workspace, confine, SandboxPolicy.host(), CommandRunner.host());
        }

        public ToolResult write(String path, String content) {
            return write(path, content, CancellationToken.none());
        }

        public ToolResult write(String path, String content, CancellationToken cancel) {
            if (cancel != null) cancel.throwIfCancelled();
            Path base = WorkspaceFs.realOrNormalized(workspace);
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                    if (confine && !parent.toRealPath().startsWith(base)) {
                        throw new JiException(JiException.Code.TOOL, "Path escapes workspace root: " + path);
                    }
                }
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
            return edit(path, oldText, newText, CancellationToken.none());
        }

        public ToolResult edit(String path, String oldText, String newText, CancellationToken cancel) {
            if (cancel != null) cancel.throwIfCancelled();
            Path file = WorkspaceFs.resolve(workspace, path, confine);
            if (!Files.isRegularFile(file)) return ToolResult.error("File not found: " + path);
            if (oldText == null || oldText.isEmpty()) return ToolResult.error("oldText must not be empty");
            try {
                String content;
                if (confine) {
                    content = WorkspaceFs.readUtf8NoFollowBounded(file, MAX_EDIT_FILE_BYTES);
                    if (content == null) return ToolResult.error("File exceeds 10MB edit limit: " + path);
                } else {
                    if (Files.size(file) > MAX_EDIT_FILE_BYTES) {
                        return ToolResult.error("File exceeds 10MB edit limit: " + path);
                    }
                    content = Files.readString(file, StandardCharsets.UTF_8);
                }
                String replacement = newText == null ? "" : newText;
                boolean crlf = content.contains("\r\n");
                String normContent = crlf ? content.replace("\r\n", "\n") : content;
                String normOld = crlf ? oldText.replace("\r\n", "\n") : oldText;
                String normReplacement = crlf ? replacement.replace("\r\n", "\n") : replacement;

                int start = normContent.indexOf(normOld);
                int end;
                if (start >= 0) {
                    if (normContent.indexOf(normOld, start + normOld.length()) >= 0) {
                        return ToolResult.error("oldText appears multiple times; provide more context");
                    }
                    end = start + normOld.length();
                } else {
                    int[] span = findUniqueTrimmedLineSpan(normContent, normOld);
                    if (span == null) return ToolResult.error("oldText not found in " + path);
                    if (span[0] < 0) return ToolResult.error("oldText appears multiple times; provide more context");
                    start = span[0];
                    end = span[1];
                }
                String matchedSlice = normContent.substring(start, end);
                if (matchedSlice.equals(normReplacement)) {
                    return ToolResult.text("No changes made to " + path);
                }
                String normUpdated = normContent.substring(0, start) + normReplacement + normContent.substring(end);
                String updated = crlf ? normUpdated.replace("\n", "\r\n") : normUpdated;
                writeAtomically(file, updated, confine);
                return ToolResult.text(formatEditDiff(path, normContent, start, matchedSlice, normReplacement));
            } catch (IOException e) {
                return ToolResult.error("Failed to edit file: " + e.getMessage());
            }
        }

        private static void writeAtomically(Path file, String content, boolean confine) throws IOException {
            Path parent = file.getParent();
            if (parent == null) {
                if (confine) WorkspaceFs.writeUtf8NoFollow(file, content);
                else Files.writeString(file, content, StandardCharsets.UTF_8);
                return;
            }
            Path tmp = Files.createTempFile(parent, ".ji-edit-", ".tmp");
            try {
                if (confine) WorkspaceFs.writeUtf8NoFollow(tmp, content);
                else Files.writeString(tmp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(
                            tmp,
                            file,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.FileSystemException fallback) {
                    if (confine) WorkspaceFs.writeUtf8NoFollow(file, content);
                    else Files.writeString(file, content, StandardCharsets.UTF_8);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }

        private record LineSpan(int start, int end, int endWithNewline, String trimmed) {}

        private static int[] findUniqueTrimmedLineSpan(String content, String oldText) {
            List<LineSpan> fileLines = splitLineSpans(content);
            String normOld = oldText.replace("\r\n", "\n");
            boolean hadTrailingNewline = normOld.endsWith("\n");
            if (hadTrailingNewline) normOld = normOld.substring(0, normOld.length() - 1);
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
            LineSpan last = fileLines.get(foundIdx + oldLines.length - 1);
            return new int[] {fileLines.get(foundIdx).start(), hadTrailingNewline ? last.endWithNewline() : last.end()};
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
                            i + 1,
                            text.substring(lineStart, lineEnd).trim()));
                    lineStart = i + 1;
                }
            }
            if (lineStart < len) {
                spans.add(new LineSpan(
                        lineStart, len, len, text.substring(lineStart, len).trim()));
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

        /**
         * Executes a shell command. An explicit {@code timeoutSeconds} is clamped to at least one
         * second and then to {@link SandboxPolicy#maxDuration()}; omission uses the policy maximum.
         */
        public ToolResult bash(String command, Optional<Integer> timeoutSeconds, AgentTool.Context ctx) {
            if (command == null || command.isBlank()) return ToolResult.error("command is required");
            ctx.cancellation().throwIfCancelled();
            Duration policyMax = sandboxPolicy.maxDuration();
            Duration effectiveDuration = timeoutSeconds
                    .map(v -> Duration.ofSeconds(Math.max(1L, v)))
                    .filter(requested -> requested.compareTo(policyMax) < 0)
                    .orElse(policyMax);
            SandboxPolicy effective = sandboxPolicy.withMaxDuration(effectiveDuration);
            Path workDir = workspace.toAbsolutePath().normalize();
            try {
                SandboxPolicy.validate(effective, commandRunner.capabilities());
                CommandRunner.Result result = commandRunner.run(
                        new CommandRunner.Command(command, workDir), effective, ctx.cancellation(), ctx::emitProgress);
                if (result.timedOut()) {
                    return ToolResult.error(
                            "Command timed out after " + formatTimeout(effectiveDuration) + "\n" + result.output());
                }
                return result.exitCode() != 0
                        ? ToolResult.error("Exit code " + result.exitCode() + "\n" + result.output())
                        : ToolResult.text(result.output());
            } catch (JiException e) {
                if (e.is(JiException.Code.ABORTED) || e.is(JiException.Code.INVALID_CONFIG)) throw e;
                return ToolResult.error(e.getMessage());
            } catch (RuntimeException e) {
                return ToolResult.error("Failed to execute command: " + e.getMessage());
            }
        }

        private static String formatTimeout(Duration duration) {
            long millis = duration.toMillis();
            if (millis < 1000) return millis + "ms";
            return BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString() + "s";
        }
    }
}
