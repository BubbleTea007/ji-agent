package io.github.bubbletea007.ji.acp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** End-to-end ACP v1 JSON-RPC 2.0 protocol tests over in-memory piped NDJSON streams. */
class JiAcpTest {

    @Test
    void initializeStreamingPromptToolCallsAndUsageUpdate() throws Exception {
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(
                        new Message.Assistant(
                                List.of(
                                        Content.thinking("Checking file first"),
                                        Content.toolCall(
                                                "tc-1", "read_file", Map.of("path", "src/Main.java", "line", 10))),
                                "test",
                                "model-a",
                                new Usage(50, 20, 0, 0, 10, 70),
                                StopReason.TOOL_USE,
                                null),
                        new Message.Assistant(
                                List.of(Content.text("All good!")),
                                "test",
                                "model-a",
                                new Usage(80, 15, 0, 0, 0, 95),
                                StopReason.STOP,
                                null)));

        AgentTool<Map<String, Object>> readTool = AgentTool.ofMap(
                        "read_file",
                        "Read a file",
                        Schema.object()
                                .required("path", Schema.string())
                                .optional("line", Schema.integer())
                                .build(),
                        (args, ctx) -> {
                            ctx.emitProgress("reading...");
                            return ToolResult.text("class Main {}");
                        })
                .readOnly();

        Agent agent = Agent.builder(model).tools(readTool).build();
        try (Harness h = new Harness(
                AcpServer.builder(agent).name("ji-test").version("1.2.3").build())) {
            // Uninitialized request must fail with -32600.
            Map<String, Object> preInit = h.callRaw(1, "session/new", Map.of("cwd", "/repo", "mcpServers", List.of()));
            assertThat(errorCode(preInit)).isEqualTo(AcpRpc.ERR_INVALID_REQUEST);

            // Initialize handshake.
            Map<String, Object> init =
                    h.call("initialize", Map.of("protocolVersion", 1, "clientCapabilities", Map.of()));
            assertThat(((Number) init.get("protocolVersion")).intValue()).isEqualTo(1);
            assertThat(asMap(init.get("agentInfo")))
                    .containsEntry("name", "ji-test")
                    .containsEntry("version", "1.2.3");
            assertThat(asMap(asMap(init.get("agentCapabilities")).get("promptCapabilities")))
                    .containsEntry("image", true)
                    .containsEntry("embeddedContext", true);

            // Create session and send multimodal prompt (text + image + resource + resource_link).
            Map<String, Object> created = h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()));
            String sid = (String) created.get("sessionId");
            assertThat(sid).isNotBlank();

            Map<String, Object> promptRes = h.call(
                    "session/prompt",
                    Map.of(
                            "sessionId",
                            sid,
                            "prompt",
                            List.of(
                                    Map.of("type", "text", "text", "Inspect Main.java"),
                                    Map.of("type", "image", "data", "aGVsbG8=", "mimeType", "image/png"),
                                    Map.of(
                                            "type",
                                            "resource",
                                            "resource",
                                            Map.of("uri", "file:///repo/README.md", "text", "Project info")),
                                    Map.of(
                                            "type",
                                            "resource_link",
                                            "uri",
                                            "file:///repo/pom.xml",
                                            "name",
                                            "pom.xml"))));
            assertThat(promptRes).containsEntry("stopReason", "end_turn");

            // Verify user prompt blocks were decoded cleanly into ji Content blocks.
            Message.User sentUser =
                    (Message.User) model.seenContexts.getFirst().messages().getFirst();
            assertThat(sentUser.content()).hasSize(4);
            assertThat(sentUser.content().get(1)).isInstanceOf(Content.Image.class);

            // Verify full ordered session/update notifications.
            List<Map<String, Object>> updates = h.drainSessionUpdates(sid);
            List<String> kinds =
                    updates.stream().map(u -> (String) u.get("sessionUpdate")).toList();
            assertThat(kinds)
                    .containsSubsequence(
                            "agent_thought_chunk",
                            "tool_call",
                            "tool_call_update",
                            "tool_call_update",
                            "agent_message_chunk",
                            "usage_update");

            Map<String, Object> toolCallStart = updates.stream()
                    .filter(u -> "tool_call".equals(u.get("sessionUpdate")))
                    .findFirst()
                    .orElseThrow();
            assertThat(toolCallStart)
                    .containsEntry("toolCallId", "tc-1")
                    .containsEntry("name", "read_file")
                    .containsEntry("kind", "read")
                    .containsEntry("status", "in_progress");
            assertThat(asList(toolCallStart.get("locations"))).hasSize(1);

            Map<String, Object> completedTool = updates.stream()
                    .filter(u ->
                            "tool_call_update".equals(u.get("sessionUpdate")) && "completed".equals(u.get("status")))
                    .findFirst()
                    .orElseThrow();
            assertThat(completedTool.get("rawOutput")).isEqualTo("class Main {}");

            // usage_update reports last-turn context window usage (95), not multi-turn cumulative sum (70 + 95 = 165).
            Map<String, Object> usageUpdate = updates.stream()
                    .filter(u -> "usage_update".equals(u.get("sessionUpdate")))
                    .findFirst()
                    .orElseThrow();
            assertThat(((Number) usageUpdate.get("used")).intValue()).isEqualTo(95);

            // Unknown method returns -32601.
            Map<String, Object> unknown = h.callRaw(99, "no/such_method", Map.of());
            assertThat(errorCode(unknown)).isEqualTo(AcpRpc.ERR_METHOD_NOT_FOUND);
        }
    }

    @Test
    void bidirectionalPermissionApprovalWithScopedAllowAlwaysCache() throws Exception {
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(
                        new Message.Assistant(
                                List.of(Content.toolCall("tc-1", "bash", Map.of("command", "rm -rf tmp"))),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        new Message.Assistant(
                                List.of(Content.toolCall("tc-2", "bash", Map.of("command", "echo hi"))),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        new Message.Assistant(
                                List.of(Content.toolCall("tc-3", "bash", Map.of("command", "echo hi"))),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        new Message.Assistant(
                                List.of(Content.toolCall("tc-4", "bash", Map.of("command", "echo different"))),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        Message.assistant("Done")));

        AtomicInteger executions = new AtomicInteger();
        AgentTool<Map<String, Object>> bash = AgentTool.ofMap(
                        "bash",
                        "Run shell command",
                        Schema.object().required("command", Schema.string()).build(),
                        (args, ctx) -> ToolResult.text("ran:" + executions.incrementAndGet()))
                .destructive();

        Agent agent = Agent.builder(model).tools(bash).build();
        AcpServer server = AcpServer.builder(agent)
                .approval(handler -> Approval.builder(handler).forDestructive().build())
                .build();

        AtomicInteger permissionPrompts = new AtomicInteger();
        try (Harness h = new Harness(server)) {
            h.onClientRequest("session/request_permission", params -> {
                int n = permissionPrompts.incrementAndGet();
                Map<String, Object> tc = asMap(params.get("toolCall"));
                assertThat(tc.get("kind")).isEqualTo("execute");
                String choice = switch (n) {
                    case 1 -> "reject_once";
                    case 2 -> "allow_always";
                    default -> "reject_once";
                };
                return Map.of("outcome", Map.of("outcome", "selected", "optionId", choice));
            });

            h.initialize(Map.of());
            String sid = (String) h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()))
                    .get("sessionId");
            Map<String, Object> res = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "Run commands"))));
            assertThat(res).containsEntry("stopReason", "end_turn");

            // 1st call rejected, 2nd ("echo hi") allow_always, 3rd (same "echo hi") cached, 4th (different cmd)
            // re-prompted & rejected.
            assertThat(permissionPrompts.get()).isEqualTo(3);
            assertThat(executions.get()).isEqualTo(2);
        }
    }

    @Test
    void refusalStopReasonMapsToAcpRefusalWhileProviderErrorReturnsRpcError() throws Exception {
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(
                        new Message.Assistant(
                                List.of(Content.text("Cannot comply.")),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.REFUSAL,
                                "Safety refusal"),
                        new Message.Assistant(
                                List.of(), "test", "model-a", Usage.ZERO, StopReason.ERROR, "Upstream 502")));

        try (Harness h = new Harness(AcpServer.of(Agent.of(model)))) {
            h.initialize(Map.of());
            String sid = (String) h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()))
                    .get("sessionId");

            Map<String, Object> refusalRes = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "bad request"))));
            assertThat(refusalRes).containsEntry("stopReason", "refusal");

            Map<String, Object> errFrame = h.callRaw(
                    55,
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "trigger error"))));
            assertThat(errorCode(errFrame)).isEqualTo(AcpRpc.ERR_INTERNAL);
        }
    }

    @Test
    void sessionCancelAbortsRunningToolPromptWithoutDeadlock() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(new Message.Assistant(
                        List.of(Content.toolCall("tc-slow", "slow_op", Map.of())),
                        "test",
                        "model-a",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null)));

        AgentTool<Map<String, Object>> slowTool =
                AgentTool.ofMap("slow_op", "Slow operation", Schema.object().build(), (args, ctx) -> {
                    toolEntered.countDown();
                    ctx.cancellation().sleep(Duration.ofSeconds(30));
                    return ToolResult.text("finished");
                });

        Agent agent = Agent.builder(model).tools(slowTool).build();
        try (Harness h = new Harness(AcpServer.of(agent))) {
            h.initialize(Map.of());
            String sid = (String) h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()))
                    .get("sessionId");

            CompletableFuture<Map<String, Object>> promptFuture = h.callAsync(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "Wait"))));

            assertThat(toolEntered.await(5, TimeUnit.SECONDS)).isTrue();
            h.notify("session/cancel", Map.of("sessionId", sid));

            Map<String, Object> result = promptFuture.get(5, TimeUnit.SECONDS);
            assertThat(result).containsEntry("stopReason", "cancelled");
        }
    }

    @Test
    void dynamicConfigSwitchingAndSessionManagerPersistenceLifecycle() throws Exception {
        ScriptedModel modelA = new ScriptedModel("openai", "gpt-5", List.of(Message.assistant("Reply from A")));
        ScriptedModel modelB =
                new ScriptedModel("anthropic", "claude-sonnet", List.of(Message.assistant("Reply from B")));
        ModelRegistry registry = ModelRegistry.of(modelA, modelB);

        SessionStore store = SessionStore.inMemory();
        Agent agent = Agent.builder(modelA).build();
        SessionManager manager = SessionManager.builder(agent, store)
                .modelRegistry(registry)
                .cwd("/workspace/app")
                .build();

        AcpServer server = AcpServer.builder(manager).modelRegistry(registry).build();
        try (Harness h = new Harness(server)) {
            Map<String, Object> init = h.initialize(Map.of());
            Map<String, Object> caps = asMap(init.get("agentCapabilities"));
            assertThat(caps).containsEntry("loadSession", true);
            assertThat(asMap(caps.get("sessionCapabilities"))).containsKeys("list", "close", "delete");

            Map<String, Object> created =
                    h.call("session/new", Map.of("cwd", "/workspace/app", "mcpServers", List.of()));
            String sid = (String) created.get("sessionId");
            assertThat(asList(created.get("configOptions"))).hasSize(2);

            // Switch model and thinking level via session/set_config_option.
            Map<String, Object> switchedModel = h.call(
                    "session/set_config_option",
                    Map.of("sessionId", sid, "configId", "model", "value", "anthropic/claude-sonnet"));
            assertThat(asList(switchedModel.get("configOptions"))).hasSize(2);

            h.call("session/set_config_option", Map.of("sessionId", sid, "configId", "thought_level", "value", "high"));

            // Prompt now runs on modelB with ThinkingLevel.HIGH.
            Map<String, Object> promptRes = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "Hello B"))));
            assertThat(promptRes).containsEntry("stopReason", "end_turn");
            assertThat(modelB.seenOptions)
                    .singleElement()
                    .extracting(ChatOptions::thinkingLevel)
                    .isEqualTo(ThinkingLevel.HIGH);
            assertThat(modelA.seenContexts).isEmpty();

            // Verify config_option_update notifications were emitted on state change.
            List<Map<String, Object>> updates = h.drainSessionUpdates(sid);
            assertThat(updates).anyMatch(u -> "config_option_update".equals(u.get("sessionUpdate")));

            // Close active session, verify session/list, then session/load replays history BEFORE returning.
            h.call("session/close", Map.of("sessionId", sid));

            Map<String, Object> listed = h.call("session/list", Map.of("cwd", "/workspace/app"));
            assertThat(asList(listed.get("sessions")))
                    .singleElement()
                    .satisfies(item -> assertThat(asMap(item)).containsEntry("sessionId", sid));

            h.call("session/load", Map.of("sessionId", sid, "cwd", "/workspace/app", "mcpServers", List.of()));
            List<Map<String, Object>> replayed = h.drainSessionUpdates(sid);
            assertThat(replayed.stream().map(u -> u.get("sessionUpdate")).toList())
                    .containsExactly("user_message_chunk", "agent_message_chunk", "available_commands_update");

            // Missing sessionId returns -32002 Resource not found.
            Map<String, Object> missing = h.callRaw(
                    77,
                    "session/load",
                    Map.of("sessionId", "does-not-exist", "cwd", "/workspace/app", "mcpServers", List.of()));
            assertThat(errorCode(missing)).isEqualTo(AcpRpc.ERR_RESOURCE_NOT_FOUND);

            // Delete removes session from store.
            h.call("session/delete", Map.of("sessionId", sid));
            assertThat(asList(h.call("session/list", Map.of()).get("sessions"))).isEmpty();
        }
    }

    @Test
    void parseErrorEmitsExplicitNullIdInferToolKindUsesWordBoundariesAndInheritsSessionManagerRegistry()
            throws Exception {
        // 1) Word-boundary tool kind classification prevents false "delete" matches on substrings like "rm".
        assertThat(AcpCodec.inferToolKind("format_code", null)).isEqualTo("other");
        assertThat(AcpCodec.inferToolKind("confirm_order", null)).isEqualTo("other");
        assertThat(AcpCodec.inferToolKind("transform_data", null)).isEqualTo("other");
        assertThat(AcpCodec.inferToolKind("rm_file", null)).isEqualTo("delete");
        assertThat(AcpCodec.inferToolKind("deleteItem", null)).isEqualTo("delete");
        assertThat(AcpCodec.inferToolKind("confirm_status", AgentTool.Annotations.READ_ONLY))
                .isEqualTo("read");
        assertThat(AcpCodec.inferToolKind("delete_cache", AgentTool.Annotations.READ_ONLY))
                .isEqualTo("read");

        // 2) JSON-RPC parse error emits explicit "id":null per spec.
        BytePipe c2s = new BytePipe();
        BytePipe s2c = new BytePipe();
        AcpServer parseServer = AcpServer.of(Agent.of(new ScriptedModel("test", "m", List.of())));
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                parseServer.serve(c2s.in(), s2c.out());
            } catch (IOException ignored) {
            }
        });
        c2s.out().write("{bad json\n".getBytes(StandardCharsets.UTF_8));
        c2s.out().flush();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(s2c.in(), StandardCharsets.UTF_8))) {
            String rawLine = br.readLine();
            assertThat(rawLine).contains("\"id\":null");
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = JsonCodec.read(rawLine, Map.class);
            assertThat(parsed).containsKey("id");
            assertThat(parsed.get("id")).isNull();
            assertThat(errorCode(parsed)).isEqualTo(AcpRpc.ERR_PARSE);
        } finally {
            c2s.out().close();
            serverThread.join(3_000);
        }

        // 3) AcpServer.builder(SessionManager) inherits SessionManager.modelRegistry() automatically.
        ScriptedModel modelA = new ScriptedModel("openai", "gpt-5", List.of(Message.assistant("A")));
        ScriptedModel modelB = new ScriptedModel("anthropic", "claude-sonnet", List.of(Message.assistant("B")));
        SessionManager manager = SessionManager.builder(Agent.of(modelA), SessionStore.inMemory())
                .modelRegistry(ModelRegistry.of(modelA, modelB))
                .build();
        try (Harness h = new Harness(AcpServer.builder(manager).build())) {
            h.initialize(Map.of());
            Map<String, Object> created = h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()));
            List<Object> opts = asList(created.get("configOptions"));
            assertThat(opts).anyMatch(o -> "model".equals(asMap(o).get("id")));
        }
    }

    @Test
    void sessionNewPersistsClientCwdForSessionListFiltering() throws Exception {
        ScriptedModel model = new ScriptedModel(
                "test", "model-a", List.of(Message.assistant("Alpha ok"), Message.assistant("Beta ok")));
        SessionStore store = SessionStore.inMemory();
        SessionManager manager = SessionManager.builder(Agent.of(model), store)
                .cwd("/default/workspace")
                .build();
        AcpServer server = AcpServer.builder(manager).build();

        try (Harness h = new Harness(server)) {
            h.initialize(Map.of());
            String sidAlpha = (String) h.call("session/new", Map.of("cwd", "/workspace/alpha", "mcpServers", List.of()))
                    .get("sessionId");
            String sidBeta = (String) h.call("session/new", Map.of("cwd", "/workspace/beta", "mcpServers", List.of()))
                    .get("sessionId");

            h.call(
                    "session/prompt",
                    Map.of("sessionId", sidAlpha, "prompt", List.of(Map.of("type", "text", "text", "a"))));
            h.call(
                    "session/prompt",
                    Map.of("sessionId", sidBeta, "prompt", List.of(Map.of("type", "text", "text", "b"))));

            List<Object> alphaOnly = asList(
                    h.call("session/list", Map.of("cwd", "/workspace/alpha")).get("sessions"));
            assertThat(alphaOnly)
                    .singleElement()
                    .satisfies(item -> assertThat(asMap(item))
                            .containsEntry("sessionId", sidAlpha)
                            .containsEntry("cwd", "/workspace/alpha"));

            List<Object> betaOnly = asList(
                    h.call("session/list", Map.of("cwd", "/workspace/beta")).get("sessions"));
            assertThat(betaOnly)
                    .singleElement()
                    .satisfies(item -> assertThat(asMap(item))
                            .containsEntry("sessionId", sidBeta)
                            .containsEntry("cwd", "/workspace/beta"));
        }
    }

    @Test
    void customFactoryReceivesMcpSpecsAndClientFsRoundTrip() throws Exception {
        AtomicReference<AcpSessionFactory.Context> capturedCtx = new AtomicReference<>();
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(
                        new Message.Assistant(
                                List.of(Content.toolCall("tc-fs", "ide_sync", Map.of())),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        Message.assistant("Synced")));

        AcpServer server = AcpServer.builder(ctx -> {
                    capturedCtx.set(ctx);
                    AgentTool<Map<String, Object>> syncTool = AgentTool.ofMap(
                            "ide_sync",
                            "Read and write via IDE client",
                            Schema.object().build(),
                            (args, tctx) -> {
                                String content = ctx.client().readTextFile(tctx.sessionId(), "/repo/a.txt", 1, 50);
                                ctx.client().writeTextFile(tctx.sessionId(), "/repo/a.txt", content.toUpperCase());
                                return ToolResult.text("updated:" + content);
                            });
                    return Agent.builder(model).tools(syncTool).build().newSession();
                })
                .build();

        AtomicReference<String> writtenContent = new AtomicReference<>();
        try (Harness h = new Harness(server)) {
            h.onClientRequest("fs/read_text_file", params -> {
                assertThat(params)
                        .containsEntry("path", "/repo/a.txt")
                        .containsEntry("line", 1)
                        .containsEntry("limit", 50);
                return Map.of("content", "unsaved buffer");
            });
            h.onClientRequest("fs/write_text_file", params -> {
                writtenContent.set((String) params.get("content"));
                return Map.of();
            });

            h.initialize(Map.of(
                    "clientCapabilities", Map.of("fs", Map.of("readTextFile", true, "writeTextFile", true)),
                    "clientInfo", Map.of("name", "intellij", "version", "2026.1")));

            String sid = (String) h.call(
                            "session/new",
                            Map.of(
                                    "cwd",
                                    "/repo",
                                    "mcpServers",
                                    List.of(
                                            Map.of(
                                                    "name",
                                                    "git",
                                                    "command",
                                                    "mcp-git",
                                                    "args",
                                                    List.of("--stdio"),
                                                    "env",
                                                    List.of(Map.of("name", "DEBUG", "value", "1"))),
                                            Map.of(
                                                    "type",
                                                    "http",
                                                    "name",
                                                    "docs",
                                                    "url",
                                                    "https://example.test/mcp",
                                                    "headers",
                                                    List.of(Map.of("name", "Authorization", "value", "Bearer x"))))))
                    .get("sessionId");

            AcpSessionFactory.Context ctx = capturedCtx.get();
            assertThat(ctx.cwd()).isEqualTo("/repo");
            assertThat(ctx.client().capabilities().readTextFile()).isTrue();
            assertThat(ctx.client().clientInfo())
                    .isPresent()
                    .get()
                    .extracting(AcpClient.ClientInfo::name)
                    .isEqualTo("intellij");
            assertThat(ctx.mcpServers()).hasSize(2);
            assertThat(ctx.mcpServers().get(0))
                    .isInstanceOfSatisfying(
                            AcpClient.McpServerSpec.Stdio.class,
                            s -> assertThat(s.command()).isEqualTo("mcp-git"));
            assertThat(ctx.mcpServers().get(1))
                    .isInstanceOfSatisfying(
                            AcpClient.McpServerSpec.Http.class,
                            s -> assertThat(s.headers()).containsEntry("Authorization", "Bearer x"));

            Map<String, Object> promptRes = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "Sync buffer"))));
            assertThat(promptRes).containsEntry("stopReason", "end_turn");
            assertThat(writtenContent.get()).isEqualTo("UNSAVED BUFFER");
        }

        // Verify unadvertised fs capability fails fast with JiException.
        try (Harness h = new Harness(AcpServer.of(Agent.builder(model).build()))) {
            AcpClient unadvertised = new AcpClient(
                    new AcpRpc(new java.io.ByteArrayInputStream(new byte[0]), new java.io.ByteArrayOutputStream()));
            assertThatThrownBy(() -> unadvertised.readTextFile("s1", "/a", null, null))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("fs/read_text_file");
        }
    }

    @Test
    void nativeDiffPreviewSlashCommandsAndPlanUpdatesWorkEndToEnd() throws Exception {
        ScriptedModel model = new ScriptedModel(
                "test",
                "model-a",
                List.of(
                        new Message.Assistant(
                                List.of(
                                        Content.toolCall(
                                                "tc-edit",
                                                "edit",
                                                Map.of(
                                                        "path",
                                                        "/repo/Main.java",
                                                        "oldText",
                                                        "int x = 1;",
                                                        "newText",
                                                        "int x = 2;")),
                                        Content.toolCall(
                                                "tc-write",
                                                "write",
                                                Map.of("path", "/repo/New.java", "content", "class New {}"))),
                                "test",
                                "model-a",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        Message.assistant("Edits applied.")));

        AcpServer server = AcpServer.builder(ctx -> {
                    AgentTool<Map<String, Object>> editTool = AgentTool.ofMap(
                            "edit",
                            "Edit file",
                            Schema.object()
                                    .required("path", Schema.string())
                                    .required("oldText", Schema.string())
                                    .required("newText", Schema.string())
                                    .build(),
                            (args, tctx) -> {
                                ctx.client()
                                        .updatePlan(
                                                tctx.sessionId(),
                                                List.of(
                                                        AcpClient.PlanEntry.inProgress("Update Main.java"),
                                                        AcpClient.PlanEntry.pending("Create New.java")));
                                return ToolResult.text("Edited " + args.get("path"));
                            });
                    AgentTool<Map<String, Object>> writeTool = AgentTool.ofMap(
                            "write",
                            "Write file",
                            Schema.object()
                                    .required("path", Schema.string())
                                    .required("content", Schema.string())
                                    .build(),
                            (args, tctx) -> ToolResult.text("Wrote " + args.get("path")));
                    return Agent.builder(model)
                            .tools(editTool, writeTool)
                            .build()
                            .newSession();
                })
                .command("ping", "Ping the agent", "target", (session, args) -> "pong:" + args)
                .build();

        try (Harness h = new Harness(server)) {
            h.initialize(Map.of());
            String sid = (String) h.call("session/new", Map.of("cwd", "/repo", "mcpServers", List.of()))
                    .get("sessionId");

            // session/new advertises built-in /clear and custom /ping via available_commands_update.
            List<Map<String, Object>> initUpdates = h.drainSessionUpdates(sid);
            Map<String, Object> cmdUpdate = initUpdates.stream()
                    .filter(u -> "available_commands_update".equals(u.get("sessionUpdate")))
                    .findFirst()
                    .orElseThrow();
            assertThat(asList(cmdUpdate.get("availableCommands")))
                    .extracting(item -> asMap(item).get("name"))
                    .containsExactly("clear", "ping");

            // Custom slash command executes directly without invoking the model.
            Map<String, Object> pingRes = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "/ping world"))));
            assertThat(pingRes).containsEntry("stopReason", "end_turn");
            assertThat(model.seenContexts).isEmpty();
            List<Map<String, Object>> pingUpdates = h.drainSessionUpdates(sid);
            assertThat(pingUpdates)
                    .singleElement()
                    .satisfies(u -> assertThat(asMap(u.get("content"))).containsEntry("text", "pong:world"));

            // Edit + write tool calls emit native ACP Diff blocks and Plan update.
            Map<String, Object> editRes = h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "Modify files"))));
            assertThat(editRes).containsEntry("stopReason", "end_turn");

            List<Map<String, Object>> updates = h.drainSessionUpdates(sid);
            assertThat(updates)
                    .anyMatch(u -> "plan".equals(u.get("sessionUpdate"))
                            && asList(u.get("entries")).size() == 2);

            Map<String, Object> editCompleted = updates.stream()
                    .filter(u -> "tool_call_update".equals(u.get("sessionUpdate"))
                            && "tc-edit".equals(u.get("toolCallId"))
                            && "completed".equals(u.get("status")))
                    .findFirst()
                    .orElseThrow();
            assertThat(asMap(asList(editCompleted.get("content")).getFirst()))
                    .containsEntry("type", "diff")
                    .containsEntry("path", "/repo/Main.java")
                    .containsEntry("oldText", "int x = 1;")
                    .containsEntry("newText", "int x = 2;");

            Map<String, Object> writeCompleted = updates.stream()
                    .filter(u -> "tool_call_update".equals(u.get("sessionUpdate"))
                            && "tc-write".equals(u.get("toolCallId"))
                            && "completed".equals(u.get("status")))
                    .findFirst()
                    .orElseThrow();
            assertThat(asMap(asList(writeCompleted.get("content")).getFirst()))
                    .containsEntry("type", "diff")
                    .containsEntry("path", "/repo/New.java")
                    .containsEntry("newText", "class New {}")
                    .doesNotContainKey("oldText");

            // Built-in /clear resets session history cleanly.
            h.call(
                    "session/prompt",
                    Map.of("sessionId", sid, "prompt", List.of(Map.of("type", "text", "text", "/clear"))));
            assertThat(h.drainSessionUpdates(sid))
                    .anyMatch(u -> "Session history cleared."
                            .equals(asMap(u.get("content")).get("text")));
        }
    }

    @Test
    void rpcCloseUnderFailingWriteStreamNeverDeadlocks() throws Exception {
        byte[] requestLine =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{}}\n".getBytes(StandardCharsets.UTF_8);
        OutputStream brokenOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken pipe");
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("broken pipe");
            }
        };
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (AcpRpc rpc = new AcpRpc(new java.io.ByteArrayInputStream(requestLine), brokenOut)) {
                rpc.serveLoop((method, params) -> Map.of("ok", true), (method, params) -> {});
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        done.get(3, TimeUnit.SECONDS);
    }

    // -------------------------------------------------------------------------
    // Minimal in-memory ACP test harness & scripted ChatModel
    // -------------------------------------------------------------------------

    @Test
    void sessionLoadColdOpenUsesOneLoadSessionReadAndDefaultVersionIsNotStale() throws Exception {
        ScriptedModel model = new ScriptedModel("test", "m", List.of(Message.assistant("hello")));
        SessionStore backing = SessionStore.inMemory();
        CountingStore store = new CountingStore(backing);
        Agent agent = Agent.of(model);
        try (SessionManager manager =
                SessionManager.builder(agent, store).cwd("/workspace/app").build()) {
            try (var warm = manager.open("cold-load")) {
                warm.run("seed");
            }
            store.reset();

            AcpServer server = AcpServer.builder(manager).build();
            try (Harness h = new Harness(server)) {
                Map<String, Object> init = h.initialize(Map.of());
                assertThat(asMap(init.get("agentInfo")).get("version")).isNotEqualTo("0.3.0");
                store.reset();
                h.call(
                        "session/load",
                        Map.of("sessionId", "cold-load", "cwd", "/workspace/app", "mcpServers", List.of()));
                assertThat(store.loadSessionCalls).isEqualTo(1);
                assertThat(store.loadCalls).isZero();
                assertThat(store.loadHeaderCalls).isZero();
            }
        }
    }

    private static final class CountingStore implements SessionStore {
        private final SessionStore delegate;
        int loadSessionCalls;
        int loadCalls;
        int loadHeaderCalls;

        CountingStore(SessionStore delegate) {
            this.delegate = delegate;
        }

        void reset() {
            loadSessionCalls = 0;
            loadCalls = 0;
            loadHeaderCalls = 0;
        }

        @Override
        public List<SessionEntry> load(String sessionId) {
            loadCalls++;
            return delegate.load(sessionId);
        }

        @Override
        public SessionData loadSession(String sessionId) {
            loadSessionCalls++;
            return delegate.loadSession(sessionId);
        }

        @Override
        public Optional<SessionHeader> loadHeader(String sessionId) {
            loadHeaderCalls++;
            return delegate.loadHeader(sessionId);
        }

        @Override
        public void writeHeader(String sessionId, SessionHeader header) {
            delegate.writeHeader(sessionId, header);
        }

        @Override
        public void append(String sessionId, SessionEntry entry) {
            delegate.append(sessionId, entry);
        }

        @Override
        public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
            delegate.appendAll(sessionId, entries);
        }

        @Override
        public void delete(String sessionId) {
            delegate.delete(sessionId);
        }

        @Override
        public Set<String> listIds() {
            return delegate.listIds();
        }

        @Override
        public boolean supportsConditionalAppend() {
            return delegate.supportsConditionalAppend();
        }

        @Override
        public boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
            return delegate.appendIfLeaf(sessionId, expectedLeafId, entries);
        }
    }

    private static final class Harness implements AutoCloseable {
        private final BytePipe clientToServer = new BytePipe();
        private final BytePipe serverToClient = new BytePipe();
        private final Thread serverThread;
        private final Thread readerThread;
        private final AtomicInteger nextId = new AtomicInteger(10);
        private final Map<Integer, CompletableFuture<Map<String, Object>>> responses =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, Function<Map<String, Object>, Object>> clientHandlers =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final BlockingQueue<Map<String, Object>> notifications = new LinkedBlockingQueue<>();

        Harness(AcpServer server) {
            this.serverThread = Thread.ofVirtual().name("acp-test-server").start(() -> {
                try {
                    server.serve(clientToServer.in(), serverToClient.out());
                } catch (IOException ignored) {
                }
            });
            this.readerThread =
                    Thread.ofVirtual().name("acp-test-client-reader").start(this::readLoop);
        }

        void onClientRequest(String method, Function<Map<String, Object>, Object> handler) {
            clientHandlers.put(method, handler);
        }

        Map<String, Object> initialize(Map<String, Object> extra) throws Exception {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("protocolVersion", 1);
            params.putAll(extra);
            return call("initialize", params);
        }

        Map<String, Object> call(String method, Map<String, Object> params) throws Exception {
            Map<String, Object> frame = callAsync(method, params).get(5, TimeUnit.SECONDS);
            return frame;
        }

        CompletableFuture<Map<String, Object>> callAsync(String method, Map<String, Object> params) throws IOException {
            int id = nextId.getAndIncrement();
            CompletableFuture<Map<String, Object>> raw = sendRequest(id, method, params);
            return raw.thenApply(frame -> {
                if (frame.containsKey("error")) {
                    throw new AssertionError("Unexpected RPC error for " + method + ": " + frame.get("error"));
                }
                return asMap(frame.get("result"));
            });
        }

        Map<String, Object> callRaw(int id, String method, Map<String, Object> params) throws Exception {
            return sendRequest(id, method, params).get(5, TimeUnit.SECONDS);
        }

        void notify(String method, Map<String, Object> params) throws IOException {
            writeJson(Map.of("jsonrpc", "2.0", "method", method, "params", params));
        }

        List<Map<String, Object>> drainSessionUpdates(String sessionId) {
            List<Map<String, Object>> out = new ArrayList<>();
            Map<String, Object> item;
            while ((item = notifications.poll()) != null) {
                if ("session/update".equals(item.get("method"))) {
                    Map<String, Object> params = asMap(item.get("params"));
                    if (sessionId.equals(params.get("sessionId"))) {
                        out.add(asMap(params.get("update")));
                    }
                }
            }
            return out;
        }

        private CompletableFuture<Map<String, Object>> sendRequest(int id, String method, Map<String, Object> params)
                throws IOException {
            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            responses.put(id, future);
            writeJson(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            return future;
        }

        private synchronized void writeJson(Map<String, Object> frame) throws IOException {
            clientToServer.out().write((JsonCodec.write(frame) + "\n").getBytes(StandardCharsets.UTF_8));
            clientToServer.out().flush();
        }

        private void readLoop() {
            try (BufferedReader br =
                    new BufferedReader(new InputStreamReader(serverToClient.in(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> msg = JsonCodec.read(line, Map.class);
                    if (msg.containsKey("method") && msg.containsKey("id")) {
                        // Inbound agent -> client request.
                        String method = (String) msg.get("method");
                        Object id = msg.get("id");
                        Function<Map<String, Object>, Object> handler = clientHandlers.get(method);
                        Object result = handler != null ? handler.apply(asMap(msg.get("params"))) : Map.of();
                        writeJson(Map.of("jsonrpc", "2.0", "id", id, "result", result));
                    } else if (msg.containsKey("method")) {
                        notifications.add(msg);
                    } else if (msg.get("id") instanceof Number n) {
                        CompletableFuture<Map<String, Object>> f = responses.remove(n.intValue());
                        if (f != null) f.complete(msg);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() throws IOException {
            clientToServer.out().close();
            try {
                serverThread.join(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            serverToClient.out().close();
            try {
                readerThread.join(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Multi-writer-safe in-memory byte pipe (unlike JDK PipedInputStream, safe with virtual threads). */
    private static final class BytePipe {
        private static final byte[] EOF = new byte[0];
        private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();

        InputStream in() {
            return new InputStream() {
                private byte[] current;
                private int pos;
                private boolean eof;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : (one[0] & 0xFF);
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (eof) return -1;
                    while (current == null || pos >= current.length) {
                        try {
                            current = chunks.take();
                            pos = 0;
                            if (current == EOF) {
                                eof = true;
                                return -1;
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return -1;
                        }
                    }
                    int copy = Math.min(len, current.length - pos);
                    System.arraycopy(current, pos, b, off, copy);
                    pos += copy;
                    return copy;
                }
            };
        }

        OutputStream out() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    chunks.add(new byte[] {(byte) b});
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    if (len <= 0) return;
                    byte[] copy = new byte[len];
                    System.arraycopy(b, off, copy, 0, len);
                    chunks.add(copy);
                }

                @Override
                public void close() {
                    chunks.add(EOF);
                }
            };
        }
    }

    private static final class ScriptedModel implements ChatModel {
        private final ModelInfo info;
        private final Queue<Message.Assistant> replies;
        final List<Prompt> seenContexts = new ArrayList<>();
        final List<ChatOptions> seenOptions = new ArrayList<>();

        ScriptedModel(String provider, String modelId, List<Message.Assistant> replies) {
            this.info = new ModelInfo(provider, modelId, 128_000, true);
            this.replies = new ArrayDeque<>(replies);
        }

        @Override
        public ModelInfo info() {
            return info;
        }

        @Override
        public Message.Assistant chat(
                Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
            seenContexts.add(request.prompt());
            seenOptions.add(request.options());
            Message.Assistant reply = replies.isEmpty() ? Message.assistant("") : replies.remove();
            if (onEvent != null) {
                for (Content block : reply.content()) {
                    if (block instanceof Content.Thinking t) {
                        onEvent.accept(new AssistantEvent.ThinkingDelta(t.thinking()));
                    } else if (block instanceof Content.Text t) {
                        onEvent.accept(new AssistantEvent.TextDelta(t.text()));
                    }
                }
            }
            return reply;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static int errorCode(Map<String, Object> frame) {
        return ((Number) asMap(frame.get("error")).get("code")).intValue();
    }
}
