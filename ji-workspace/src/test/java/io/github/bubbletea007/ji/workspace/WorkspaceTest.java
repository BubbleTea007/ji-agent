package io.github.bubbletea007.ji.workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceTest {

    @TempDir
    Path workspace;

    @Test
    void standardToolsTextImageAndBashWorkAndBlockSymlinkEscapes() throws Exception {
        var writer = new StandardTools.WriteToolset(workspace, true);
        var reader = new StandardTools.ReadOnlyToolset(workspace, true);

        // Text CRUD + whitespace-tolerant edit with unified diff + grep(glob, contextLines) + ignored build dirs
        assertThat(writer.write("hello.txt", "line 0\n    hello world\nline 2").isError())
                .isFalse();
        ToolResult editRes = writer.edit("hello.txt", "  hello world\n  line 2", "    hello ji-agent\nline 2");
        assertThat(editRes.isError()).isFalse();
        assertThat(editRes.text())
                .contains("Edited hello.txt")
                .contains("@@ -2,2 +2,2 @@")
                .contains("+    hello ji-agent");
        assertThat(reader.read("hello.txt", Optional.empty(), Optional.empty()).text())
                .contains("2:     hello ji-agent");
        assertThat(reader.grep(
                                "ji-agent",
                                Optional.empty(),
                                Optional.of("**/*.txt"),
                                Optional.of(1),
                                CancellationToken.none())
                        .text())
                .contains("hello.txt-1-line 0")
                .contains("hello.txt:2:    hello ji-agent")
                .contains("hello.txt-3-line 2");
        assertThat(reader.find(Optional.empty(), Optional.of("**/*.txt")).text())
                .contains("hello.txt");
        assertThat(reader.ls(Optional.empty()).text()).contains("hello.txt");

        // Edit trailing-newline trimmed match does not double newlines
        assertThat(writer.write("trim.txt", "  alpha\n  beta\n").isError()).isFalse();
        assertThat(writer.edit("trim.txt", "    alpha\n  beta\n", "gamma\nbeta\n")
                        .isError())
                .isFalse();
        assertThat(Files.readString(workspace.resolve("trim.txt"))).isEqualTo("gamma\nbeta\n");

        // Valid in-workspace symlink is readable by grep without throwing
        Files.createSymbolicLink(workspace.resolve("alias.txt"), workspace.resolve("trim.txt"));
        assertThat(reader.grep("gamma", Optional.empty(), Optional.empty(), Optional.empty(), CancellationToken.none())
                        .text())
                .contains("alias.txt:1:gamma");

        // Hierarchical .gitignore / .ignore rules (including malformed class patterns) are honored safely
        Files.writeString(workspace.resolve(".gitignore"), "target/\n*.log\n!keep.log\n[unclosed\n[z-a]\n");
        Files.createDirectories(workspace.resolve("target/classes"));
        Files.writeString(workspace.resolve("target/classes/gen.txt"), "ignored-build-noise");
        Files.writeString(workspace.resolve("debug.log"), "ignored-log-noise");
        Files.writeString(workspace.resolve("keep.log"), "kept-important-log");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("sub/.gitignore"), "local_tmp.txt\n");
        Files.writeString(workspace.resolve("sub/local_tmp.txt"), "nested-ignored-noise");
        Files.writeString(workspace.resolve("sub/real.txt"), "nested-real-code");

        String found = reader.find(Optional.empty(), Optional.empty()).text();
        assertThat(found)
                .contains("keep.log")
                .contains("sub/real.txt")
                .doesNotContain("target")
                .doesNotContain("debug.log")
                .doesNotContain("local_tmp.txt");
        assertThat(reader.grep("noise", Optional.empty(), Optional.empty(), Optional.empty(), CancellationToken.none())
                        .text())
                .isEmpty();
        assertThat(reader.grep(
                                "kept-important-log",
                                Optional.empty(),
                                Optional.empty(),
                                Optional.empty(),
                                CancellationToken.none())
                        .text())
                .contains("keep.log:1:kept-important-log");
        assertThat(reader.find(Optional.of("sub"), Optional.empty()).text())
                .contains("real.txt")
                .doesNotContain("local_tmp.txt");

        byte[] pngBytes = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47};
        Files.write(workspace.resolve("logo.png"), pngBytes);
        ToolResult imgRes = reader.read("logo.png", Optional.empty(), Optional.empty());
        assertThat(imgRes.content()).singleElement().isInstanceOfSatisfying(Content.Image.class, img -> {
            assertThat(img.mimeType()).isEqualTo("image/png");
            assertThat(Base64.getDecoder().decode(img.data())).isEqualTo(pngBytes);
        });

        // Bash streaming + timeout
        StringBuilder progress = new StringBuilder();
        var ctx = AgentTool.Context.builder("c1", "bash")
                .sessionId("s1")
                .runContext(new io.github.bubbletea007.ji.core.RunContext())
                .progressSink(u -> progress.append(u.text()))
                .build();
        assertThat(writer.bash("echo hi-stream", Optional.of(5), ctx).text()).contains("hi-stream");
        assertThat(progress.toString()).contains("hi-stream");
        boolean isWindows = System.getProperty("os.name", "")
                .toLowerCase(java.util.Locale.ROOT)
                .contains("win");
        String sleepCmd = isWindows ? "ping -n 11 127.0.0.1 >nul" : "sleep 10";
        assertThat(writer.bash(sleepCmd, Optional.of(1), ctx).text()).contains("timed out");

        // Security: existing symlink read, file symlink grep, and dangling symlink write MUST all be blocked
        Path outside = Files.createTempFile("ji-outside-", ".txt");
        Path outsideNew = outside.resolveSibling("ji-dangling-target-" + System.nanoTime() + ".txt");
        try {
            Files.writeString(outside, "TOP_SECRET_VALUE");
            Files.createSymbolicLink(workspace.resolve("leak.txt"), outside);
            Files.createSymbolicLink(workspace.resolve("dangling.txt"), outsideNew);
            Files.createSymbolicLink(workspace.resolve("chained.txt"), workspace.resolve("dangling.txt"));

            assertThatThrownBy(() -> reader.read("leak.txt", Optional.empty(), Optional.empty()))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("escapes workspace");
            assertThat(reader.grep(
                                    "TOP_SECRET_VALUE",
                                    Optional.empty(),
                                    Optional.empty(),
                                    Optional.empty(),
                                    CancellationToken.none())
                            .text())
                    .doesNotContain("TOP_SECRET_VALUE");
            assertThatThrownBy(() -> writer.write("dangling.txt", "pwned"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("escapes workspace");
            assertThatThrownBy(() -> writer.write("chained.txt", "pwned"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("escapes workspace");
            assertThat(outsideNew).doesNotExist();
        } finally {
            Files.deleteIfExists(outside);
            Files.deleteIfExists(outsideNew);
        }
    }

    @Test
    void workspaceComposesToolsResourcesWithoutEscapingParentDirAndIsolatesChildren() throws Exception {
        Path parent = workspace.resolve("parent");
        Path childDir = parent.resolve("tenant-a");
        Files.createDirectories(childDir);
        Files.writeString(parent.resolve("AGENTS.md"), "PARENT_SECRET_RULE");
        Files.writeString(childDir.resolve("AGENTS.md"), "Child rule.");
        Files.writeString(childDir.resolve("CLAUDE.md"), "CLAUDE_IGNORED_RULE");

        // Safe default: Workspace.of(path) defaults to READ_ONLY (bash/write/edit require explicit allTools).
        Workspace ws = Workspace.of(childDir);
        assertThat(ws.toolsMode()).isEqualTo(Workspace.ToolsMode.READ_ONLY);
        assertThat(Workspace.allTools(childDir).toolsMode()).isEqualTo(Workspace.ToolsMode.ALL);
        assertThat(ws.allTools().toolsMode()).isEqualTo(Workspace.ToolsMode.ALL);
        List<ChatModel.Request> captured = new ArrayList<>();
        ChatModel model = stubModel(captured, "ok");
        Agent agent = Agent.builder(model).systemPrompt("Base.").plugin(ws).build();
        assertThat(agent.tools()).extracting(AgentTool::name).containsExactlyInAnyOrder("read", "ls", "find", "grep");
        agent.run("hi");

        String prompt = captured.getFirst().prompt().systemPrompt();
        assertThat(prompt)
                .contains("Base.")
                .contains("Child rule.")
                .doesNotContain("PARENT_SECRET_RULE")
                .doesNotContain("CLAUDE_IGNORED_RULE");

        // Workspace containing ONLY CLAUDE.md loads nothing (only standard AGENTS.md is supported).
        Path claudeOnlyDir = workspace.resolve("claude-only");
        Files.createDirectories(claudeOnlyDir);
        Files.writeString(claudeOnlyDir.resolve("CLAUDE.md"), "CLAUDE_ONLY_RULE");
        List<ChatModel.Request> claudeOnlyCaptured = new ArrayList<>();
        Agent.builder(stubModel(claudeOnlyCaptured, "ok"))
                .systemPrompt("Base.")
                .plugin(Workspace.of(claudeOnlyDir))
                .build()
                .run("hi");
        assertThat(claudeOnlyCaptured.getFirst().prompt().systemPrompt())
                .isEqualTo("Base.")
                .doesNotContain("CLAUDE_ONLY_RULE");

        Workspace nested = ws.resolve("sub");
        assertThat(nested.path()).isEqualTo(childDir.toRealPath().resolve("sub"));
        assertThatThrownBy(() -> ws.resolve("../escape")).isInstanceOf(IllegalArgumentException.class);

        // Workspace.offloadToolOutput writes to .ji/artifacts/ and returns a workspace-relative path.
        String bigLog = "HEAD-" + "Z".repeat(300) + "-TAIL";
        var offloadInterceptor = ws.offloadToolOutput(100);
        var tc = AgentInterceptor.ToolCall.of("s1", 1, Content.toolCall("call_1", "logs", Map.of()));
        var offloaded = offloadInterceptor.interceptTool(tc, c -> ToolResult.text(bigLog));
        assertThat(offloaded.text()).contains(".ji/artifacts/logs-call_1.txt");
        assertThat(Files.readString(childDir.resolve(".ji/artifacts/logs-call_1.txt")))
                .isEqualTo(bigLog);

        // Security: symlinked offload artifacts directory must be rejected.
        Path outsideDir = Files.createTempDirectory("ji-offload-escape-");
        Path wsDir = workspace.resolve("offload-sec");
        Path symlinkArtifacts = wsDir.resolve(".ji/artifacts");
        try {
            Files.createDirectories(wsDir.resolve(".ji"));
            Files.createSymbolicLink(symlinkArtifacts, outsideDir);
            Workspace secWs = Workspace.of(wsDir);
            var offload = secWs.offloadToolOutput(40);
            var call = AgentInterceptor.ToolCall.of("s1", 1, Content.toolCall("c1", "dump", Map.of()));
            ToolResult offRes = offload.interceptTool(call, c -> ToolResult.text("X".repeat(100)));
            assertThat(offRes.text()).contains("[truncated ").doesNotContain(".ji/artifacts");
        } finally {
            Files.deleteIfExists(symlinkArtifacts);
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    void bashScrubsSensitiveEnvironmentVariablesByDefaultAndHonorsAllowlist() {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("OPENAI_API_KEY", "sk-secret");
        env.put("ANTHROPIC_API_KEY", "ant-secret");
        env.put("CUSTOM_DB_PASSWORD", "pw");
        env.put("MY_APP_TOKEN", "tok");
        env.put("ALLOWED_TOKEN", "keep-me");
        io.github.bubbletea007.ji.ai.SecretRedactor.scrubEnvironment(env, java.util.Set.of("ALLOWED_TOKEN"));
        assertThat(env).containsEntry("PATH", "/usr/bin").containsEntry("ALLOWED_TOKEN", "keep-me");
        assertThat(env).doesNotContainKeys("OPENAI_API_KEY", "ANTHROPIC_API_KEY", "CUSTOM_DB_PASSWORD", "MY_APP_TOKEN");
    }

    private static ChatModel stubModel(List<ChatModel.Request> sink, String... replies) {
        Queue<String> queue = new ArrayDeque<>(List.of(replies));
        ModelInfo info = new ModelInfo("stub", "stub-1", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                if (sink != null) sink.add(request);
                String text = queue.isEmpty() ? "" : queue.poll();
                return new Message.Assistant(
                        List.of(Content.text(text)), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null);
            }
        };
    }
}
