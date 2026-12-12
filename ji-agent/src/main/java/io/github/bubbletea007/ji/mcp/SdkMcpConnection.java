package io.github.bubbletea007.ji.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

import tools.jackson.databind.json.JsonMapper;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.AgentTool;

/**
 * Package-private {@link McpConnection} backed by the official Java MCP SDK, supporting both
 * session-based ({@code initialize}) and stateless {@code 2026-07-28} ({@code server/discover})
 * protocols without leaking any SDK types across {@link McpConnection}.
 */
final class SdkMcpConnection {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapper(MAPPER);
    private static final String CLIENT_VERSION = resolveVersion();

    private SdkMcpConnection() {}

    static McpConnection connect(McpConnection.ServerConfig config) {
        Objects.requireNonNull(config, "config");
        return switch (config.protocol()) {
            case SESSION -> connectSession(config);
            case STATELESS -> connectStateless(config);
            case AUTO -> {
                try {
                    yield connectSession(config);
                } catch (JiException sessionErr) {
                    try {
                        yield connectStateless(config);
                    } catch (JiException statelessErr) {
                        sessionErr.addSuppressed(statelessErr);
                        throw sessionErr;
                    }
                }
            }
        };
    }

    private static McpConnection connectSession(McpConnection.ServerConfig config) {
        McpSyncClient client = McpClient.sync(buildLegacyTransport(config))
                .requestTimeout(config.timeout())
                .clientInfo(new McpSchema.Implementation("ji-agent", CLIENT_VERSION))
                .build();
        try {
            client.initialize();
        } catch (RuntimeException error) {
            closeQuietly(client::closeGracefully);
            throw new JiException(
                    JiException.Code.TOOL, "Failed to initialize MCP server '" + config.name() + "'", error);
        }
        return new Adapter(
                config.name(),
                cursor -> {
                    McpSchema.ListToolsResult r = cursor == null ? client.listTools() : client.listTools(cursor);
                    if (r == null) return null;
                    List<McpConnection.ToolDef> defs = r.tools() == null
                            ? List.of()
                            : r.tools().stream()
                                    .map(t -> new McpConnection.ToolDef(
                                            t.name(),
                                            t.description(),
                                            Schema.fromMap(t.inputSchema()),
                                            t.annotations() == null
                                                    ? AgentTool.Annotations.UNTRUSTED
                                                    : mapAnnotations(
                                                            t.annotations().readOnlyHint(),
                                                            t.annotations().destructiveHint(),
                                                            t.annotations().idempotentHint(),
                                                            t.annotations().openWorldHint())))
                                    .toList();
                    return new Page(defs, r.nextCursor());
                },
                (toolName, args) -> {
                    McpSchema.CallToolResult raw = client.callTool(McpSchema.CallToolRequest.builder(toolName)
                            .arguments(args)
                            .build());
                    if (raw == null) return new McpConnection.CallResult(List.of(), null, false);
                    return new McpConnection.CallResult(
                            mapLegacyContent(raw.content()),
                            toStructuredMap(raw.structuredContent()),
                            Boolean.TRUE.equals(raw.isError()));
                },
                client::closeGracefully);
    }

    private static McpConnection connectStateless(McpConnection.ServerConfig config) {
        io.modelcontextprotocol.modern.client.transport.McpClientTransport transport = buildModernTransport(config);
        io.modelcontextprotocol.modern.client.McpSyncClient client =
                io.modelcontextprotocol.modern.client.McpClient.sync(transport)
                        .jsonMapper(JSON)
                        .clientInfo(io.modelcontextprotocol.modern.McpSchema.Implementation.builder(
                                        "ji-agent", CLIENT_VERSION)
                                .build())
                        .roundTimeout(config.timeout())
                        .callTimeout(config.timeout())
                        .build();
        try {
            client.discover();
        } catch (RuntimeException error) {
            if (transport instanceof AutoCloseable c) closeQuietly(c::close);
            throw new JiException(
                    JiException.Code.TOOL, "Failed to discover stateless MCP server '" + config.name() + "'", error);
        }
        return new Adapter(
                config.name(),
                cursor -> {
                    var spec = client.tools();
                    if (cursor != null) spec = spec.cursor(cursor);
                    var r = spec.list();
                    if (r == null) return null;
                    List<McpConnection.ToolDef> defs = r.tools() == null
                            ? List.of()
                            : r.tools().stream()
                                    .map(t -> new McpConnection.ToolDef(
                                            t.name(),
                                            t.description(),
                                            Schema.fromMap(t.inputSchema()),
                                            t.annotations() == null
                                                    ? AgentTool.Annotations.UNTRUSTED
                                                    : mapAnnotations(
                                                            t.annotations().readOnlyHint(),
                                                            t.annotations().destructiveHint(),
                                                            t.annotations().idempotentHint(),
                                                            t.annotations().openWorldHint())))
                                    .toList();
                    return new Page(defs, r.nextCursor());
                },
                (toolName, args) -> {
                    var raw = client.tool(toolName).arguments(args).call();
                    if (raw == null) return new McpConnection.CallResult(List.of(), null, false);
                    return new McpConnection.CallResult(
                            mapModernContent(raw.content()),
                            toStructuredMap(raw.structuredContent()),
                            Boolean.TRUE.equals(raw.isError()));
                },
                transport instanceof AutoCloseable c ? c::close : () -> {});
    }

    private record Page(List<McpConnection.ToolDef> tools, String nextCursor) {}

    @FunctionalInterface
    private interface ToolCaller {
        McpConnection.CallResult call(String toolName, Map<String, Object> args);
    }

    @FunctionalInterface
    private interface QuietClose {
        void run() throws Exception;
    }

    private enum CallState {
        RUNNING,
        CANCELLED,
        COMPLETED
    }

    private static final class Adapter implements McpConnection {
        private final String serverName;
        private final Function<String, Page> pageFetcher;
        private final ToolCaller caller;
        private final QuietClose closer;

        Adapter(String serverName, Function<String, Page> pageFetcher, ToolCaller caller, QuietClose closer) {
            this.serverName = serverName;
            this.pageFetcher = pageFetcher;
            this.caller = caller;
            this.closer = closer;
        }

        @Override
        public String serverName() {
            return serverName;
        }

        @Override
        public List<ToolDef> listTools() {
            try {
                List<ToolDef> defs = new ArrayList<>();
                String cursor = null;
                do {
                    Page page = pageFetcher.apply(cursor);
                    if (page == null) break;
                    defs.addAll(page.tools());
                    cursor = page.nextCursor();
                } while (cursor != null && !cursor.isBlank());
                return List.copyOf(defs);
            } catch (RuntimeException error) {
                throw new JiException(
                        JiException.Code.TOOL, "Failed to list tools from MCP server '" + serverName + "'", error);
            }
        }

        @Override
        public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal) {
            if (signal == null || signal == CancellationToken.none()) {
                return runCall(
                        serverName, toolName, () -> caller.call(toolName, arguments == null ? Map.of() : arguments));
            }
            signal.throwIfCancelled();

            Thread callerThread = Thread.currentThread();
            Object lock = new Object();
            CallState[] state = {CallState.RUNNING};
            CancellationToken.Subscription subscription = null;
            CallResult result = null;
            RuntimeException failure = null;
            boolean cancelledByUs = false;

            try {
                subscription = signal.onCancel(() -> {
                    synchronized (lock) {
                        if (state[0] == CallState.RUNNING) {
                            state[0] = CallState.CANCELLED;
                            callerThread.interrupt();
                        }
                    }
                });
                // Re-check after registration: onCancel runs immediately for an already-cancelled token.
                if (!signal.isCancelled()) {
                    result = caller.call(toolName, arguments == null ? Map.of() : arguments);
                }
            } catch (RuntimeException error) {
                failure = error;
            } finally {
                synchronized (lock) {
                    cancelledByUs = state[0] == CallState.CANCELLED;
                    if (state[0] == CallState.RUNNING) state[0] = CallState.COMPLETED;
                }
                if (subscription != null) subscription.close();
                if (cancelledByUs) Thread.interrupted();
            }

            if (cancelledByUs || signal.isCancelled()) {
                if (failure instanceof JiException je && je.code() == JiException.Code.ABORTED) throw je;
                throw new JiException(
                        JiException.Code.ABORTED,
                        "MCP tool '" + toolName + "' on server '" + serverName + "' was cancelled",
                        failure);
            }
            if (failure != null) {
                if (failure instanceof JiException je) throw je;
                throw new JiException(
                        JiException.Code.TOOL,
                        "MCP tool '" + toolName + "' on server '" + serverName + "' failed: " + failure.getMessage(),
                        failure);
            }
            return result;
        }

        @Override
        public void close() {
            closeQuietly(closer);
        }
    }

    private static McpConnection.CallResult runCall(
            String serverName, String toolName, Supplier<McpConnection.CallResult> action) {
        try {
            return action.get();
        } catch (JiException e) {
            throw e;
        } catch (RuntimeException error) {
            throw new JiException(
                    JiException.Code.TOOL,
                    "MCP tool '" + toolName + "' on server '" + serverName + "' failed: " + error.getMessage(),
                    error);
        }
    }

    private static List<Content> mapLegacyContent(List<McpSchema.Content> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Content> blocks = new ArrayList<>(raw.size());
        for (McpSchema.Content item : raw) {
            if (item instanceof McpSchema.TextContent t) blocks.add(new Content.Text(t.text()));
            else if (item instanceof McpSchema.ImageContent img)
                blocks.add(new Content.Image(img.data(), img.mimeType()));
            else if (item instanceof McpSchema.EmbeddedResource er
                    && er.resource() instanceof McpSchema.TextResourceContents trc)
                blocks.add(new Content.Text(trc.text()));
            else if (item != null) blocks.add(new Content.Text(item.toString()));
        }
        return blocks;
    }

    private static List<Content> mapModernContent(List<io.modelcontextprotocol.modern.McpSchema.Content> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Content> blocks = new ArrayList<>(raw.size());
        for (io.modelcontextprotocol.modern.McpSchema.Content item : raw) {
            if (item instanceof io.modelcontextprotocol.modern.McpSchema.TextContent t)
                blocks.add(new Content.Text(t.text()));
            else if (item instanceof io.modelcontextprotocol.modern.McpSchema.ImageContent img)
                blocks.add(new Content.Image(img.data(), img.mimeType()));
            else if (item instanceof io.modelcontextprotocol.modern.McpSchema.EmbeddedResource er
                    && er.resource() instanceof io.modelcontextprotocol.modern.McpSchema.TextResourceContents trc)
                blocks.add(new Content.Text(trc.text()));
            else if (item != null) blocks.add(new Content.Text(item.toString()));
        }
        return blocks;
    }

    private static Map<String, Object> toStructuredMap(Object value) {
        if (value == null) return null;
        return value instanceof Map<?, ?> ? JsonCodec.toMap(value) : Map.of("value", value);
    }

    /**
     * Maps MCP {@code ToolAnnotations} applying official MCP specification defaults when hints are
     * omitted ({@code readOnlyHint=false}, {@code destructiveHint=true} unless read-only,
     * {@code idempotentHint=false}, {@code openWorldHint=true}).
     */
    static AgentTool.Annotations mapAnnotations(
            Boolean readOnly, Boolean destructive, Boolean idempotent, Boolean openWorld) {
        boolean ro = Boolean.TRUE.equals(readOnly);
        boolean dest = !ro && !Boolean.FALSE.equals(destructive);
        boolean idem = Boolean.TRUE.equals(idempotent);
        boolean open = !Boolean.FALSE.equals(openWorld);
        return new AgentTool.Annotations(ro, dest, idem, open);
    }

    private static ServerParameters buildServerParameters(McpConnection.ServerConfig.Stdio stdio) {
        ServerParameters.Builder params =
                ServerParameters.builder(stdio.command()).args(stdio.args());
        if (!stdio.env().isEmpty()) params.env(stdio.env());
        return params.build();
    }

    private static McpClientTransport buildLegacyTransport(McpConnection.ServerConfig config) {
        return switch (config) {
            case McpConnection.ServerConfig.Stdio stdio -> new StdioClientTransport(buildServerParameters(stdio), JSON);
            case McpConnection.ServerConfig.Http http -> {
                var reqBuilder = java.net.http.HttpRequest.newBuilder();
                http.headers().forEach(reqBuilder::header);
                var tb = HttpClientStreamableHttpTransport.builder(http.url())
                        .jsonMapper(JSON)
                        .requestBuilder(reqBuilder);
                if (http.headerSupplier() != null) {
                    tb.httpRequestCustomizer((builder, method, uri, body, ctx) -> {
                        Map<String, String> dynamic = http.headerSupplier().get();
                        if (dynamic != null) dynamic.forEach(builder::setHeader);
                    });
                }
                yield tb.build();
            }
        };
    }

    private static io.modelcontextprotocol.modern.client.transport.McpClientTransport buildModernTransport(
            McpConnection.ServerConfig config) {
        return switch (config) {
            case McpConnection.ServerConfig.Stdio stdio ->
                StdioMcpClientTransport.builder(buildServerParameters(stdio))
                        .jsonMapper(JSON)
                        .start();
            case McpConnection.ServerConfig.Http http -> {
                var tb = HttpClientMcpTransport.builder(http.url())
                        .connectTimeout(http.timeout())
                        .jsonMapper(JSON);
                if (!http.headers().isEmpty() || http.headerSupplier() != null) {
                    tb.requestCustomizer(McpHttpRequestCustomizer.fromSync((req, headers, ctx) -> {
                        http.headers().forEach(headers::set);
                        if (http.headerSupplier() != null) {
                            Map<String, String> dynamic = http.headerSupplier().get();
                            if (dynamic != null) dynamic.forEach(headers::set);
                        }
                    }));
                }
                yield tb.build();
            }
        };
    }

    private static void closeQuietly(QuietClose action) {
        try {
            action.run();
        } catch (Exception ignored) {
        }
    }

    private static String resolveVersion() {
        Package pkg = SdkMcpConnection.class.getPackage();
        String v = pkg != null ? pkg.getImplementationVersion() : null;
        return (v != null && !v.isBlank()) ? v : "dev";
    }
}
