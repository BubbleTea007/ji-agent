package io.github.bubbletea007.ji.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiAgentTest {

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
        assertThat(reader.grep("ji-agent", Optional.empty(), Optional.of("*.txt"), Optional.of(1))
                        .text())
                .contains("hello.txt-1-line 0")
                .contains("hello.txt:2:    hello ji-agent")
                .contains("hello.txt-3-line 2");
        assertThat(reader.ls(Optional.empty()).text()).contains("hello.txt");

        // Hierarchical .gitignore / .ignore rules (dir-only, glob, negation, nested, ancestor) are honored
        // automatically
        Files.writeString(workspace.resolve(".gitignore"), "target/\n*.log\n!keep.log\n");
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
        assertThat(reader.grep("noise", Optional.empty(), Optional.empty(), Optional.empty())
                        .text())
                .isEmpty();
        assertThat(reader.grep("kept-important-log", Optional.empty(), Optional.empty(), Optional.empty())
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
        var ctx = new AgentTool.Context(
                "s1", "c1", null, "bash", CancellationToken.none(), null, u -> progress.append(u.text()));
        assertThat(writer.bash("echo hi-stream", Optional.of(5), ctx).text()).contains("hi-stream");
        assertThat(progress.toString()).contains("hi-stream");
        assertThat(writer.bash("sleep 10", Optional.of(1), ctx).text()).contains("timed out");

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
            assertThat(reader.grep("TOP_SECRET_VALUE", Optional.empty(), Optional.empty(), Optional.empty())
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
        Path skillDir = childDir.resolve(".pi/skills/review");
        Files.createDirectories(skillDir);
        Files.writeString(parent.resolve("AGENTS.md"), "PARENT_SECRET_RULE");
        Files.writeString(childDir.resolve("AGENTS.md"), "Child rule.");
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: review\ndescription: \"\n---\n");

        Workspace ws = Workspace.of(childDir).readOnly();
        List<ChatModel.Request> captured = new ArrayList<>();
        ChatModel model = stubModel(captured, "ok");
        Agent agent = Agent.builder(model).systemPrompt("Base.").plugin(ws).build();
        agent.run("hi");

        String prompt = captured.getFirst().context().systemPrompt();
        assertThat(prompt)
                .contains("Base.")
                .contains("Child rule.")
                .contains("review")
                .doesNotContain("PARENT_SECRET_RULE");
        assertThat(ws.sessionStore()).isSameAs(ws.sessionStore());

        Workspace nested = ws.resolve("sub");
        assertThat(nested.path()).isEqualTo(childDir.resolve("sub"));
        assertThatThrownBy(() -> ws.resolve("../escape")).isInstanceOf(IllegalArgumentException.class);

        // Workspace.offloadToolOutput writes to .ji/artifacts/ and returns a workspace-relative path.
        String bigLog = "HEAD-" + "Z".repeat(300) + "-TAIL";
        var offloadInterceptor = ws.offloadToolOutput(100);
        var tc = new io.github.bubbletea007.ji.core.AgentInterceptor.ToolCall(
                "s1", 1, null, Content.toolCall("call_1", "logs", Map.of()), null, Map.of(), null);
        var offloaded = offloadInterceptor.interceptTool(tc, c -> ToolResult.text(bigLog));
        assertThat(offloaded.text()).contains(".ji/artifacts/logs-call_1.txt");
        assertThat(Files.readString(childDir.resolve(".ji/artifacts/logs-call_1.txt")))
                .isEqualTo(bigLog);
    }

    @Test
    void jsonlSessionStoreSelfHealsCrashTailPreservesUnknownEntriesAndValidatesIds() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve(".sessions"));
        Agent agent = Agent.of(stubModel(null, "ok", "after-heal"));
        try (SessionManager sessions = SessionManager.of(agent, store)) {
            // Opening and closing an unused session does not create an empty file on disk
            try (AgentSession unused = sessions.open("unused_empty")) {
                assertThat(store.directory().resolve("unused_empty.jsonl")).doesNotExist();
            }
            assertThat(store.directory().resolve("unused_empty.jsonl")).doesNotExist();

            try (AgentSession s = sessions.open("valid_1.0")) {
                s.run("hi");
            }
        }
        Path file = store.directory().resolve("valid_1.0.jsonl");
        Files.writeString(
                file,
                "{\"type\":\"future_metric\",\"id\":\"f1\",\"parentId\":null,\"timestamp\":\"2026-01-01T00:00:00Z\",\"score\":99}\n"
                        + "{\"type\":\"message\",\"id\":\"broken",
                StandardOpenOption.APPEND);

        // First load skips & truncates the incomplete tail so subsequent append stays 100% valid
        var loaded = store.load("valid_1.0");
        assertThat(loaded).hasSize(3);
        assertThat(loaded.getLast()).isInstanceOfSatisfying(SessionEntry.Unknown.class, u -> {
            assertThat(u.rawType()).isEqualTo("future_metric");
            assertThat(u.extra()).containsEntry("score", 99);
        });
        store.append("valid_1.0", new SessionEntry.Message("after1", "f1", null, Message.user("recovered")));
        assertThat(store.load("valid_1.0")).hasSize(4);

        store.appendAll("batch_1", loaded);
        assertThat(store.load("batch_1")).hasSize(3);
        assertThatThrownBy(() -> store.load("../escape")).isInstanceOf(IllegalArgumentException.class);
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
