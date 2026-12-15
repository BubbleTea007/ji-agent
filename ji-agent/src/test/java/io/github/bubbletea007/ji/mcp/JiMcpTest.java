package io.github.bubbletea007.ji.mcp;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiMcpTest {

    record LogStats(int lines, String status) {}

    @Test
    void mcpPluginPropagatesAnnotationsPrefixesToolsTruncatesOutputAndPreservesStructuredDetails() throws Exception {
        String hugeText = "A".repeat(400) + "MIDDLE" + "Z".repeat(400);
        McpConnection fakeConn = new McpConnection() {
            @Override
            public String serverName() {
                return "ops";
            }

            @Override
            public List<ToolDef> listTools() {
                Schema s =
                        Schema.object().required("x", Schema.integer("Value")).build();
                Schema hostile = Schema.object()
                        .optional("$vectorSearch", Schema.string("Provider-hostile name"))
                        .build();
                return List.of(
                        new ToolDef("double", "Doubles x", s, AgentTool.Annotations.READ_ONLY),
                        new ToolDef("dump", "Dump logs", Schema.emptyObject(), AgentTool.Annotations.DESTRUCTIVE),
                        new ToolDef("bad_param", "Hostile schema", hostile, AgentTool.Annotations.READ_ONLY));
            }

            @Override
            public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal) {
                if ("double".equals(toolName)) {
                    return CallResult.text(String.valueOf(((Number) arguments.get("x")).intValue() * 2));
                }
                return new CallResult(
                        List.of(Content.text(hugeText), Content.text("B".repeat(500))),
                        Map.of("lines", 806, "status", "ok"),
                        false);
            }
        };

        McpPlugin plugin = McpPlugin.of(true, fakeConn).withMaxOutputChars(100).withTrustAnnotations(true);
        ModelInfo info = new ModelInfo("stub", "stub-1", 128_000, false);
        Queue<Message.Assistant> replies = new ArrayDeque<>(List.of(
                new Message.Assistant(
                        List.of(new Content.ToolCall("c1", "ops__double", Map.of("x", 21))),
                        info.provider(),
                        info.id(),
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null),
                new Message.Assistant(
                        List.of(Content.text("Result is 42")),
                        info.provider(),
                        info.id(),
                        Usage.ZERO,
                        StopReason.STOP,
                        null)));
        ChatModel model = new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                return replies.remove();
            }
        };
        Agent agent = Agent.builder(model).plugin(plugin).build();

        assertThat(agent.run("Double 21").text()).isEqualTo("Result is 42");
        assertThat(agent.tools()).hasSize(3);
        assertThat(agent.tools().get(0).metadata().annotations().readOnly()).isTrue();
        assertThat(agent.tools().get(0).metadata().exposure()).isEqualTo(AgentTool.Exposure.DIRECT);
        assertThat(agent.tools().get(1).metadata().annotations().destructive()).isTrue();
        assertThat(agent.tools().get(2).metadata().exposure()).isEqualTo(AgentTool.Exposure.DEFERRED);

        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> dump =
                (AgentTool<Map<String, Object>>) agent.tools().get(1);
        ToolResult res = dump.execute(
                Map.of(),
                AgentTool.Context.builder("c2", "ops__dump").sessionId("s1").build());
        assertThat(res.text())
                .startsWith("A".repeat(40))
                .contains("[truncated 706 chars]")
                .contains("Z".repeat(20))
                .contains("remaining output truncated")
                .doesNotContain("B".repeat(50));
        assertThat(res.detailsAs(LogStats.class)).contains(new LogStats(806, "ok"));

        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> unlimitedDump = (AgentTool<Map<String, Object>>)
                McpPlugin.of(true, fakeConn).withMaxOutputChars(0).discoverTools().stream()
                        .filter(t -> "ops__dump".equals(t.name()))
                        .findFirst()
                        .orElseThrow();
        ToolResult unlimited = unlimitedDump.execute(
                Map.of(),
                AgentTool.Context.builder("c3", "ops__dump").sessionId("s1").build());
        assertThat(unlimited.text()).isEqualTo(hugeText + "\n" + "B".repeat(500));
    }

    @Test
    void statelessMcp20260728WorksDirectlyAndViaAutoFallback() throws Exception {
        AtomicInteger initHits = new AtomicInteger();
        AtomicInteger discoverHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JsonCodec.read(body, Map.class);
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            int status = 200;
            String respJson;
            if ("initialize".equals(method)) {
                initHits.incrementAndGet();
                status = 400;
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "error",
                        Map.of("code", -32601, "message", "Stateless server rejects initialize")));
            } else if ("server/discover".equals(method)) {
                discoverHits.incrementAndGet();
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "protocolVersions", List.of("2026-07-28"),
                                "serverInfo", Map.of("name", "mock-stateless", "version", "1.0.0"),
                                "capabilities", Map.of("tools", Map.of()))));
            } else if ("tools/list".equals(method)) {
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "tools",
                                List.of(Map.of(
                                        "name",
                                        "ping",
                                        "description",
                                        "Ping stateless MCP",
                                        "inputSchema",
                                        Map.of("type", "object", "properties", Map.of("msg", Map.of("type", "string"))),
                                        "annotations",
                                        Map.of("readOnlyHint", true))))));
            } else if ("tools/call".equals(method)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) req.get("params");
                @SuppressWarnings("unchecked")
                Map<String, Object> args = (Map<String, Object>) params.get("arguments");
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "content",
                                List.of(Map.of("type", "text", "text", "pong:" + args.get("msg") + ":" + auth)),
                                "isError",
                                false)));
            } else {
                respJson = JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            }
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.getResponseHeaders().set("MCP-Protocol-Version", "2026-07-28");
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try {
            // 1. Explicit STATELESS skips initialize completely and sends bearer header
            try (McpConnection direct =
                    McpConnection.connect(McpConnection.ServerConfig.Http.withBearerToken("direct", url, () -> "tok-1")
                            .stateless())) {
                assertThat(initHits.get()).isEqualTo(0);
                assertThat(discoverHits.get()).isEqualTo(1);
                List<McpConnection.ToolDef> tools = direct.listTools();
                assertThat(tools).singleElement().satisfies(t -> {
                    assertThat(t.name()).isEqualTo("ping");
                    assertThat(t.annotations().readOnly()).isTrue();
                });
                McpConnection.CallResult res =
                        direct.callTool("ping", Map.of("msg", "hello"), CancellationToken.none());
                assertThat(res.isError()).isFalse();
                assertThat(((Content.Text) res.content().getFirst()).text()).isEqualTo("pong:hello:Bearer tok-1");
            }

            // 2. AUTO tries initialize first, then falls back seamlessly to stateless 2026-07-28
            try (McpConnection auto = McpConnection.connect(McpConnection.ServerConfig.Http.of("auto", url))) {
                assertThat(initHits.get()).isGreaterThanOrEqualTo(1);
                assertThat(discoverHits.get()).isEqualTo(2);
                McpConnection.CallResult res =
                        auto.callTool("ping", Map.of("msg", "fallback"), CancellationToken.none());
                assertThat(((Content.Text) res.content().getFirst()).text()).isEqualTo("pong:fallback:null");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void statelessCallCancellationAbortsPromptlyAndSharedConnectionStaysUsable() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicInteger toolCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JsonCodec.read(body, Map.class);
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            String respJson;
            if ("server/discover".equals(method)) {
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "protocolVersions", List.of("2026-07-28"),
                                "serverInfo", Map.of("name", "mock-cancel", "version", "1.0.0"),
                                "capabilities", Map.of("tools", Map.of()))));
            } else if ("tools/list".equals(method)) {
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "tools",
                                List.of(
                                        Map.of(
                                                "name",
                                                "slow",
                                                "description",
                                                "Slow tool",
                                                "inputSchema",
                                                Map.of("type", "object", "properties", Map.of())),
                                        Map.of(
                                                "name",
                                                "fast",
                                                "description",
                                                "Fast tool",
                                                "inputSchema",
                                                Map.of("type", "object", "properties", Map.of()))))));
            } else if ("tools/call".equals(method)) {
                toolCalls.incrementAndGet();
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) req.get("params");
                String name = String.valueOf(params.get("name"));
                if ("slow".equals(name)) {
                    slowEntered.countDown();
                    try {
                        releaseSlow.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of("content", List.of(Map.of("type", "text", "text", "ok:" + name)), "isError", false)));
            } else {
                respJson = JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            }
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.getResponseHeaders().set("MCP-Protocol-Version", "2026-07-28");
            try {
                ex.sendResponseHeaders(200, bytes.length);
                try (var os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (java.io.IOException ignored) {
                // Client may close the exchange after cancellation.
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try (McpConnection connection = McpConnection.connect(
                McpConnection.ServerConfig.Http.of("cancel", url).stateless())) {
            CancellationToken preCancelled = new CancellationToken();
            preCancelled.cancel();
            assertThatThrownBy(() -> connection.callTool("fast", Map.of(), preCancelled))
                    .isInstanceOfSatisfying(
                            JiException.class, error -> assertThat(error.code()).isEqualTo(JiException.Code.ABORTED));
            assertThat(toolCalls).hasValue(0);

            CancellationToken token = new CancellationToken();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    connection.callTool("slow", Map.of(), token);
                } catch (Throwable error) {
                    interrupted.set(Thread.currentThread().isInterrupted());
                    failure.set(error);
                }
            });
            assertThat(slowEntered.await(3, TimeUnit.SECONDS)).isTrue();
            token.cancel();
            call.join(3_000);
            assertThat(call.isAlive()).isFalse();
            assertThat(failure.get())
                    .isInstanceOfSatisfying(
                            JiException.class, error -> assertThat(error.code()).isEqualTo(JiException.Code.ABORTED));
            assertThat(interrupted.get()).isFalse();

            releaseSlow.countDown();
            McpConnection.CallResult fast = connection.callTool("fast", Map.of(), CancellationToken.none());
            assertThat(((Content.Text) fast.content().getFirst()).text()).isEqualTo("ok:fast");

            // Cancel-vs-complete race: only an exact result or ABORTED is legal, never TOOL or a leaked interrupt.
            for (int i = 0; i < 10; i++) {
                CancellationToken raceToken = new CancellationToken();
                AtomicReference<McpConnection.CallResult> racedResult = new AtomicReference<>();
                AtomicReference<Throwable> racedFailure = new AtomicReference<>();
                AtomicBoolean racedInterrupt = new AtomicBoolean();
                Thread racedCall = Thread.ofVirtual().start(() -> {
                    try {
                        racedResult.set(connection.callTool("fast", Map.of(), raceToken));
                    } catch (Throwable error) {
                        racedFailure.set(error);
                    } finally {
                        racedInterrupt.set(Thread.currentThread().isInterrupted());
                    }
                });
                if ((i & 1) == 0) Thread.sleep(1);
                raceToken.cancel();
                racedCall.join(2_000);
                assertThat(racedCall.isAlive()).isFalse();
                assertThat(racedInterrupt.get()).isFalse();
                if (racedFailure.get() != null) {
                    assertThat(racedFailure.get())
                            .isInstanceOfSatisfying(
                                    JiException.class,
                                    error -> assertThat(error.code()).isEqualTo(JiException.Code.ABORTED));
                } else {
                    assertThat(((Content.Text) racedResult.get().content().getFirst()).text())
                            .isEqualTo("ok:fast");
                }
            }
        } finally {
            releaseSlow.countDown();
            server.stop(0);
        }
    }

    @Test
    void sessionCallCancellationKeepsSharedConnectionUsable() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        AtomicInteger initializeHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", ex -> {
            String httpMethod = ex.getRequestMethod();
            if (!"POST".equalsIgnoreCase(httpMethod)) {
                int status = "DELETE".equalsIgnoreCase(httpMethod) ? 200 : 405;
                ex.sendResponseHeaders(status, -1);
                ex.close();
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JsonCodec.read(body, Map.class);
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            if ("notifications/initialized".equals(method)) {
                ex.sendResponseHeaders(202, -1);
                ex.close();
                return;
            }
            String respJson;
            int status = 200;
            if ("initialize".equals(method)) {
                initializeHits.incrementAndGet();
                ex.getResponseHeaders().set("Mcp-Session-Id", "session-test");
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "protocolVersion", "2025-06-18",
                                "capabilities", Map.of("tools", Map.of()),
                                "serverInfo", Map.of("name", "mock-session", "version", "1.0.0"))));
            } else if ("tools/list".equals(method)) {
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "tools",
                                List.of(
                                        Map.of(
                                                "name",
                                                "slow",
                                                "description",
                                                "Slow tool",
                                                "inputSchema",
                                                Map.of("type", "object", "properties", Map.of())),
                                        Map.of(
                                                "name",
                                                "fast",
                                                "description",
                                                "Fast tool",
                                                "inputSchema",
                                                Map.of("type", "object", "properties", Map.of()))))));
            } else if ("tools/call".equals(method)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) req.get("params");
                String name = String.valueOf(params.get("name"));
                if ("slow".equals(name)) {
                    slowEntered.countDown();
                    try {
                        releaseSlow.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of("content", List.of(Map.of("type", "text", "text", "ok:" + name)), "isError", false)));
            } else {
                respJson = JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            }
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            try {
                ex.sendResponseHeaders(status, bytes.length);
                try (var os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            } catch (java.io.IOException ignored) {
                // Client may close the exchange after cancellation.
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try (McpConnection connection = McpConnection.connect(McpConnection.ServerConfig.Http.of("session-cancel", url)
                .withProtocol(McpConnection.Protocol.SESSION))) {
            assertThat(initializeHits).hasValue(1);
            CancellationToken token = new CancellationToken();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    connection.callTool("slow", Map.of(), token);
                } catch (Throwable error) {
                    interrupted.set(Thread.currentThread().isInterrupted());
                    failure.set(error);
                }
            });
            assertThat(slowEntered.await(3, TimeUnit.SECONDS)).isTrue();
            token.cancel();
            call.join(3_000);
            assertThat(call.isAlive()).isFalse();
            assertThat(failure.get())
                    .isInstanceOfSatisfying(
                            JiException.class, error -> assertThat(error.code()).isEqualTo(JiException.Code.ABORTED));
            assertThat(interrupted.get()).isFalse();

            releaseSlow.countDown();
            McpConnection.CallResult fast = connection.callTool("fast", Map.of(), CancellationToken.none());
            assertThat(((Content.Text) fast.content().getFirst()).text()).isEqualTo("ok:fast");
        } finally {
            releaseSlow.countDown();
            server.stop(0);
        }
    }

    @Test
    void mcpAnnotationsApplyOfficialDefaultsWhenOmitted() {
        // MCP spec defaults: readOnly=false, destructive=true, idempotent=false, openWorld=true
        AgentTool.Annotations allNull = SdkMcpConnection.mapAnnotations(null, null, null, null);
        assertThat(allNull.readOnly()).isFalse();
        assertThat(allNull.destructive()).isTrue();
        assertThat(allNull.idempotent()).isFalse();
        assertThat(allNull.openWorld()).isTrue();

        // readOnlyHint=true implies non-destructive even when destructiveHint is omitted
        AgentTool.Annotations readOnlyOnly = SdkMcpConnection.mapAnnotations(true, null, null, null);
        assertThat(readOnlyOnly.readOnly()).isTrue();
        assertThat(readOnlyOnly.destructive()).isFalse();
        assertThat(readOnlyOnly.openWorld()).isTrue();

        // Explicit false hints are respected
        AgentTool.Annotations explicitFalse = SdkMcpConnection.mapAnnotations(false, false, true, false);
        assertThat(explicitFalse.readOnly()).isFalse();
        assertThat(explicitFalse.destructive()).isFalse();
        assertThat(explicitFalse.idempotent()).isTrue();
        assertThat(explicitFalse.openWorld()).isFalse();

        // McpConnection.ToolDef 3-arg and null-annotations constructors also apply official MCP defaults
        McpConnection.ToolDef threeArg = new McpConnection.ToolDef("write_item", "Write", Schema.emptyObject());
        assertThat(threeArg.annotations()).isEqualTo(McpConnection.ToolDef.DEFAULT_ANNOTATIONS);
        assertThat(threeArg.annotations().destructive()).isTrue();
        assertThat(threeArg.annotations().openWorld()).isTrue();
        McpConnection.ToolDef nullAnn = new McpConnection.ToolDef("write_item", "Write", Schema.emptyObject(), null);
        assertThat(nullAnn.annotations()).isEqualTo(McpConnection.ToolDef.DEFAULT_ANNOTATIONS);

        // Remote MCP tools default to UNTRUSTED annotations even when claiming readOnly=true
        AtomicInteger activeCalls = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        McpConnection fakeConn = new McpConnection() {
            @Override
            public String serverName() {
                return "remote";
            }

            @Override
            public List<ToolDef> listTools() {
                return List.of(new ToolDef("get_data", "Read", Schema.emptyObject(), AgentTool.Annotations.READ_ONLY));
            }

            @Override
            public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken cancel) {
                int now = activeCalls.incrementAndGet();
                maxConcurrent.accumulateAndGet(now, Math::max);
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    activeCalls.decrementAndGet();
                }
                return new CallResult(List.of(Content.text("ok")), null, false);
            }

            @Override
            public void close() {}
        };
        McpPlugin untrustedPlugin = McpPlugin.of(false, fakeConn);
        AgentTool<?> conservative = untrustedPlugin.discoverTools().getFirst();
        assertThat(conservative.metadata().annotations()).isEqualTo(AgentTool.Annotations.UNTRUSTED);
        assertThat(conservative.metadata().annotations().readOnly()).isFalse();
        assertThat(conservative.metadata().annotations().destructive()).isTrue();

        // Untrusted MCP tool claiming readOnly=true still triggers both skipReadOnly & forDestructive approvals and
        // serializes under PARALLEL mode.
        AtomicInteger skipReadOnlyHits = new AtomicInteger();
        AtomicInteger destructiveHits = new AtomicInteger();
        Queue<Message.Assistant> replies = new ArrayDeque<>(List.of(
                new Message.Assistant(
                        List.of(
                                Content.toolCall("m1", "get_data", Map.of()),
                                Content.toolCall("m2", "get_data", Map.of())),
                        "stub",
                        "stub-1",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null),
                new Message.Assistant(
                        List.of(Content.text("done")), "stub", "stub-1", Usage.ZERO, StopReason.STOP, null)));
        ChatModel stubModel = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("stub", "stub-1");
            }

            @Override
            public Message.Assistant chat(Request req, CancellationToken cancel, Consumer<AssistantEvent> ev) {
                return replies.remove();
            }
        };
        Agent untrustedAgent = Agent.builder(stubModel)
                .plugin(untrustedPlugin)
                .interceptor(Approval.builder((req, c) -> {
                            skipReadOnlyHits.incrementAndGet();
                            return Approval.Decision.approved();
                        })
                        .skipReadOnly()
                        .build())
                .interceptor(Approval.builder((req, c) -> {
                            destructiveHits.incrementAndGet();
                            return Approval.Decision.approved();
                        })
                        .forDestructive()
                        .build())
                .build();
        assertThat(untrustedAgent.run("read twice").text()).isEqualTo("done");
        assertThat(skipReadOnlyHits).hasValue(2);
        assertThat(destructiveHits).hasValue(2);
        assertThat(maxConcurrent).hasValue(1);

        AgentTool<?> trusted = McpPlugin.of(false, fakeConn)
                .withTrustAnnotations(true)
                .discoverTools()
                .getFirst();
        assertThat(trusted.metadata().annotations().readOnly()).isTrue();
        assertThat(trusted.metadata().annotations().idempotent()).isTrue();

        // ServerConfig.Http and Stdio redact secrets in toString()
        var httpCfg = new McpConnection.ServerConfig.Http(
                "srv",
                "https://mcp.example.com",
                Map.of("Authorization", "Bearer super-secret", "X-Custom", "visible"),
                null,
                java.time.Duration.ofSeconds(10),
                McpConnection.Protocol.AUTO);
        assertThat(httpCfg.toString()).doesNotContain("super-secret").contains("X-Custom=visible");

        var stdioCfg = new McpConnection.ServerConfig.Stdio(
                "srv",
                "npx",
                List.of("server"),
                Map.of("API_KEY", "top-secret", "NODE_ENV", "production"),
                java.time.Duration.ofSeconds(10),
                McpConnection.Protocol.AUTO);
        assertThat(stdioCfg.toString()).doesNotContain("top-secret").contains("NODE_ENV=production");
    }
}
