package io.github.bubbletea007.ji.mcp;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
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
