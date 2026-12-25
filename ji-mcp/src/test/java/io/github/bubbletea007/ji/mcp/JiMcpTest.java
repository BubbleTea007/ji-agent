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

    @Test
    void mcpHardeningValidatesConfigCollisionsAndAutoFallbackNarrowing() {
        // Blank names / non-positive timeouts rejected
        assertThatThrownBy(() -> McpConnection.ServerConfig.Http.of(" ", "https://mcp.example.com"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpConnection.ServerConfig.Http.of("s", "https://mcp.example.com")
                        .withTimeout(java.time.Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        McpConnection.ServerConfig.Stdio.of("s", "npx").withTimeout(java.time.Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        // URL query credentials redacted in toString()
        var urlWithSecret = McpConnection.ServerConfig.Http.of("s", "https://mcp.example.com/sse?api_key=leak-123");
        assertThat(urlWithSecret.toString()).doesNotContain("leak-123");

        // Duplicate unprefixed tool names fail fast
        McpConnection c1 = fakeSingleTool("s1", "search");
        McpConnection c2 = fakeSingleTool("s2", "search");
        assertThatThrownBy(() -> McpPlugin.of(false, c1, c2).discoverTools())
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
        assertThat(McpPlugin.of(true, c1, c2).discoverTools())
                .extracting(AgentTool::name)
                .containsExactly("s1__search", "s2__search");

        // Protocol.AUTO skips stateless fallback on 401/403, timeout, or cancellation
        assertThat(SdkMcpConnection.shouldFallbackToStateless(new RuntimeException("HTTP 401 Unauthorized")))
                .isFalse();
        assertThat(SdkMcpConnection.shouldFallbackToStateless(new RuntimeException("HTTP 403 Forbidden")))
                .isFalse();
        assertThat(SdkMcpConnection.shouldFallbackToStateless(new JiException(JiException.Code.ABORTED, "cancelled")))
                .isFalse();
        assertThat(SdkMcpConnection.shouldFallbackToStateless(new RuntimeException("JSON-RPC -32601 Method not found")))
                .isTrue();
    }

    @Test
    void mcpBuilderMapsNonTextContentDetectsCyclicPaginationAndSupportsIdempotentClose() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/ok", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JsonCodec.read(body, Map.class);
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            String respJson = switch (method) {
                case "server/discover" ->
                    JsonCodec.write(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "result",
                            Map.of(
                                    "protocolVersions", List.of("2026-07-28"),
                                    "serverInfo", Map.of("name", "mock-rich", "version", "1.0.0"),
                                    "capabilities", Map.of("tools", Map.of()))));
                case "tools/list" ->
                    JsonCodec.write(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "result",
                            Map.of(
                                    "tools",
                                    List.of(Map.of(
                                            "name",
                                            "inspect",
                                            "description",
                                            "Returns mixed content",
                                            "inputSchema",
                                            Map.of("type", "object", "properties", Map.of()),
                                            "annotations",
                                            Map.of("readOnlyHint", true))))));
                case "tools/call" ->
                    JsonCodec.write(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "result",
                            Map.of(
                                    "content",
                                    List.of(
                                            Map.of("type", "text", "text", "summary"),
                                            Map.of("type", "image", "mimeType", "image/png", "data", "aGVsbG8="),
                                            Map.of("type", "audio", "mimeType", "audio/mpeg", "data", "AA=="),
                                            Map.of("type", "resource_link", "uri", "file:///doc.md", "name", "doc.md"),
                                            Map.of(
                                                    "type",
                                                    "resource",
                                                    "resource",
                                                    Map.of(
                                                            "uri",
                                                            "file:///bin.dat",
                                                            "mimeType",
                                                            "application/octet-stream",
                                                            "blob",
                                                            "AQID"))),
                                    "isError",
                                    false)));
                default -> JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            };
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.getResponseHeaders().set("MCP-Protocol-Version", "2026-07-28");
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.createContext("/cycle", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JsonCodec.read(body, Map.class);
            Object id = req.get("id");
            String method = String.valueOf(req.get("method"));
            String respJson = switch (method) {
                case "server/discover" ->
                    JsonCodec.write(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "result",
                            Map.of(
                                    "protocolVersions", List.of("2026-07-28"),
                                    "serverInfo", Map.of("name", "mock-cycle", "version", "1.0.0"),
                                    "capabilities", Map.of("tools", Map.of()))));
                case "tools/list" ->
                    JsonCodec.write(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            id,
                            "result",
                            Map.of(
                                    "tools",
                                    List.of(Map.of(
                                            "name",
                                            "loop",
                                            "description",
                                            "Loop tool",
                                            "inputSchema",
                                            Map.of("type", "object", "properties", Map.of()))),
                                    "nextCursor",
                                    "page-1")));
                default -> JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            };
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.getResponseHeaders().set("MCP-Protocol-Version", "2026-07-28");
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            McpPlugin plugin = McpPlugin.builder()
                    .server(McpConnection.ServerConfig.Http.of("rich", base + "/ok")
                            .stateless())
                    .prefixToolNames(true)
                    .maxOutputChars(500)
                    .trustAnnotations(true)
                    .connect();
            try (plugin) {
                List<AgentTool<?>> tools = plugin.discoverTools();
                assertThat(tools).singleElement().satisfies(t -> {
                    assertThat(t.name()).isEqualTo("rich__inspect");
                    assertThat(t.metadata().annotations().readOnly()).isTrue();
                });
                @SuppressWarnings("unchecked")
                AgentTool<Map<String, Object>> inspect = (AgentTool<Map<String, Object>>) tools.getFirst();
                ToolResult res = inspect.execute(
                        Map.of(),
                        AgentTool.Context.builder("c1", "rich__inspect")
                                .sessionId("s1")
                                .build());
                assertThat(res.content()).anyMatch(Content.Image.class::isInstance);
                assertThat(res.text())
                        .contains("summary")
                        .contains("[audio content: audio/mpeg]")
                        .contains("[resource_link uri=file:///doc.md name=doc.md]")
                        .doesNotContain("[unsupported MCP content: ResourceLink]")
                        .contains("[binary resource: application/octet-stream (4 base64 chars)]");
            }
            // Idempotent close must not throw on second invocation.
            plugin.close();

            try (McpConnection cyclic = McpConnection.connect(
                    McpConnection.ServerConfig.Http.of("cycle", base + "/cycle").stateless())) {
                assertThatThrownBy(cyclic::listTools)
                        .isInstanceOfSatisfying(
                                JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TOOL))
                        .hasMessageContaining("cyclic pagination cursor");
            }

            // Closed SdkMcpConnection fails fast on subsequent listTools/callTool calls.
            McpConnection closedConn = McpConnection.connect(
                    McpConnection.ServerConfig.Http.of("closed", base + "/ok").stateless());
            closedConn.close();
            assertThatThrownBy(closedConn::listTools)
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TOOL))
                    .hasMessageContaining("closed");
            assertThatThrownBy(() -> closedConn.callTool("inspect", Map.of(), CancellationToken.none()))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TOOL))
                    .hasMessageContaining("closed");

            // Hostile MCP exposed tool names (containing spaces or colons) auto-defer cleanly.
            McpPlugin hostileNamePlugin = McpPlugin.of(false, fakeSingleTool("srv", "bad tool:name"));
            assertThat(hostileNamePlugin.discoverTools())
                    .singleElement()
                    .extracting(t -> t.metadata().exposure())
                    .isEqualTo(AgentTool.Exposure.DEFERRED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outputSchemaValidatesStructuredContentAndResourceLinkWorksAcrossBothProtocols() throws Exception {
        // 1. Unit test: fake McpConnection verifying valid, invalid, missing structuredContent, and isError bypass
        Schema outSchema = Schema.object()
                .required("count", Schema.integer("Count"))
                .required("status", Schema.string("Status"))
                .build();
        AtomicReference<McpConnection.CallResult> scripted = new AtomicReference<>();
        McpConnection fake = new McpConnection() {
            @Override
            public String serverName() {
                return "val";
            }

            @Override
            public List<ToolDef> listTools() {
                return List.of(new ToolDef(
                        "report",
                        "Returns structured report",
                        Schema.emptyObject(),
                        AgentTool.Annotations.READ_ONLY,
                        outSchema));
            }

            @Override
            public CallResult callTool(String name, Map<String, Object> arguments, CancellationToken signal) {
                return scripted.get();
            }
        };
        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> reportTool = (AgentTool<Map<String, Object>>)
                McpPlugin.of(false, fake).discoverTools().getFirst();
        AgentTool.Context ctx = AgentTool.Context.builder("c1", "report").build();

        scripted.set(new McpConnection.CallResult(
                List.of(Content.text("ok")), Map.of("count", 3, "status", "ready"), false));
        assertThat(reportTool.execute(Map.of(), ctx).isError()).isFalse();

        scripted.set(new McpConnection.CallResult(List.of(Content.text("ok")), Map.of("count", "not-an-int"), false));
        ToolResult invalidRes = reportTool.execute(Map.of(), ctx);
        assertThat(invalidRes.isError()).isTrue();
        assertThat(invalidRes.text()).contains("invalid structuredContent");

        scripted.set(new McpConnection.CallResult(List.of(Content.text("ok")), null, false));
        ToolResult missingRes = reportTool.execute(Map.of(), ctx);
        assertThat(missingRes.isError()).isTrue();
        assertThat(missingRes.text()).contains("no structuredContent");

        scripted.set(new McpConnection.CallResult(List.of(Content.text("upstream boom")), null, true));
        ToolResult serverErr = reportTool.execute(Map.of(), ctx);
        assertThat(serverErr.isError()).isTrue();
        assertThat(serverErr.text()).isEqualTo("upstream boom");

        // 2. Dual-protocol HTTP integration test (SESSION and STATELESS 2026-07-28)
        Map<String, Object> outputSchemaMap = Map.of(
                "type", "object", "properties", Map.of("ok", Map.of("type", "boolean")), "required", List.of("ok"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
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
            if ("initialize".equals(method)) {
                ex.getResponseHeaders().set("Mcp-Session-Id", "session-schema");
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "protocolVersion", "2025-11-25",
                                "capabilities", Map.of("tools", Map.of()),
                                "serverInfo", Map.of("name", "mock-schema", "version", "1.0.0"))));
            } else if ("server/discover".equals(method)) {
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "protocolVersions", List.of("2026-07-28"),
                                "serverInfo", Map.of("name", "mock-schema", "version", "1.0.0"),
                                "capabilities", Map.of("tools", Map.of()))));
                ex.getResponseHeaders().set("MCP-Protocol-Version", "2026-07-28");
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
                                        "check",
                                        "description",
                                        "Schema check",
                                        "inputSchema",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of("valid", Map.of("type", "boolean"))),
                                        "outputSchema",
                                        outputSchemaMap)))));
            } else if ("tools/call".equals(method)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) req.get("params");
                @SuppressWarnings("unchecked")
                Map<String, Object> args = (Map<String, Object>) params.get("arguments");
                boolean valid = Boolean.TRUE.equals(args.get("valid"));
                respJson = JsonCodec.write(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "result",
                        Map.of(
                                "content",
                                List.of(Map.of(
                                        "type",
                                        "resource_link",
                                        "uri",
                                        "file:///docs/spec.md",
                                        "name",
                                        "spec",
                                        "mimeType",
                                        "text/markdown",
                                        "description",
                                        "Spec doc")),
                                "structuredContent",
                                Map.of("ok", valid ? true : "nope"),
                                "isError",
                                false)));
            } else {
                respJson = JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
            }
            byte[] bytes = respJson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try {
            for (McpConnection.Protocol proto :
                    List.of(McpConnection.Protocol.SESSION, McpConnection.Protocol.STATELESS)) {
                try (McpConnection conn = McpConnection.connect(
                        McpConnection.ServerConfig.Http.of("p", url).withProtocol(proto))) {
                    assertThat(conn.listTools())
                            .singleElement()
                            .satisfies(td -> assertThat(td.outputSchema()).isNotNull());
                    @SuppressWarnings("unchecked")
                    AgentTool<Map<String, Object>> check = (AgentTool<Map<String, Object>>)
                            McpPlugin.of(false, conn).discoverTools().getFirst();
                    ToolResult good = check.execute(Map.of("valid", true), ctx);
                    assertThat(good.isError()).isFalse();
                    assertThat(good.text())
                            .contains(
                                    "[resource_link uri=file:///docs/spec.md name=spec mimeType=text/markdown description=Spec doc]")
                            .contains("\"ok\":true")
                            .doesNotContain("[unsupported MCP content");
                    ToolResult bad = check.execute(Map.of("valid", false), ctx);
                    assertThat(bad.isError()).isTrue();
                    assertThat(bad.text()).contains("invalid structuredContent");
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private static McpConnection fakeSingleTool(String server, String toolName) {
        return new McpConnection() {
            @Override
            public String serverName() {
                return server;
            }

            @Override
            public List<ToolDef> listTools() {
                return List.of(new ToolDef(toolName, "desc", Schema.emptyObject()));
            }

            @Override
            public CallResult callTool(String name, Map<String, Object> arguments, CancellationToken signal) {
                return CallResult.text("ok");
            }
        };
    }
}
