package io.github.bubbletea007.ji.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
    private static final String CLIENT_VERSION = OptionalVersion.resolve();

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
        return new SessionAdapter(config, client);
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
        return new StatelessAdapter(config, client, transport instanceof AutoCloseable c ? c : null);
    }

    private static final class SessionAdapter implements McpConnection {
        private final ServerConfig config;
        private final McpSyncClient client;

        private SessionAdapter(ServerConfig config, McpSyncClient client) {
            this.config = config;
            this.client = client;
        }

        @Override
        public String serverName() {
            return config.name();
        }

        @Override
        public List<ToolDef> listTools() {
            try {
                List<ToolDef> defs = new ArrayList<>();
                String cursor = null;
                do {
                    McpSchema.ListToolsResult result = cursor == null ? client.listTools() : client.listTools(cursor);
                    if (result == null) break;
                    if (result.tools() != null) {
                        for (McpSchema.Tool tool : result.tools()) {
                            defs.add(new ToolDef(
                                    tool.name(),
                                    tool.description(),
                                    Schema.fromMap(tool.inputSchema()),
                                    mapLegacyAnnotations(tool.annotations())));
                        }
                    }
                    cursor = result.nextCursor();
                } while (cursor != null && !cursor.isBlank());
                return List.copyOf(defs);
            } catch (RuntimeException error) {
                throw new JiException(
                        JiException.Code.TOOL, "Failed to list tools from MCP server '" + config.name() + "'", error);
            }
        }

        @Override
        public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal) {
            if (signal != null) signal.throwIfCancelled();
            McpSchema.CallToolResult raw;
            try {
                raw = client.callTool(McpSchema.CallToolRequest.builder(toolName)
                        .arguments(arguments == null ? Map.of() : arguments)
                        .build());
            } catch (RuntimeException error) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "MCP tool '" + toolName + "' on '" + config.name() + "' failed: " + error.getMessage(),
                        error);
            }
            if (signal != null) signal.throwIfCancelled();
            if (raw == null) return new CallResult(List.of(), null, false);
            List<Content> blocks = new ArrayList<>();
            if (raw.content() != null) {
                for (McpSchema.Content item : raw.content()) {
                    if (item instanceof McpSchema.TextContent text) {
                        blocks.add(new Content.Text(text.text()));
                    } else if (item instanceof McpSchema.ImageContent img) {
                        blocks.add(new Content.Image(img.data(), img.mimeType()));
                    } else if (item instanceof McpSchema.EmbeddedResource er
                            && er.resource() instanceof McpSchema.TextResourceContents trc) {
                        blocks.add(new Content.Text(trc.text()));
                    } else if (item != null) {
                        blocks.add(new Content.Text(item.toString()));
                    }
                }
            }
            Map<String, Object> structured = toStructuredMap(raw.structuredContent());
            return new CallResult(blocks, structured, Boolean.TRUE.equals(raw.isError()));
        }

        @Override
        public void close() {
            closeQuietly(client::closeGracefully);
        }
    }

    private static final class StatelessAdapter implements McpConnection {
        private final ServerConfig config;
        private final io.modelcontextprotocol.modern.client.McpSyncClient client;
        private final AutoCloseable closeableTransport;

        private StatelessAdapter(
                ServerConfig config,
                io.modelcontextprotocol.modern.client.McpSyncClient client,
                AutoCloseable closeableTransport) {
            this.config = config;
            this.client = client;
            this.closeableTransport = closeableTransport;
        }

        @Override
        public String serverName() {
            return config.name();
        }

        @Override
        public List<ToolDef> listTools() {
            try {
                List<ToolDef> defs = new ArrayList<>();
                String cursor = null;
                do {
                    var spec = client.tools();
                    if (cursor != null) spec = spec.cursor(cursor);
                    io.modelcontextprotocol.modern.McpSchema.ListToolsResult result = spec.list();
                    if (result == null) break;
                    if (result.tools() != null) {
                        for (io.modelcontextprotocol.modern.McpSchema.Tool tool : result.tools()) {
                            defs.add(new ToolDef(
                                    tool.name(),
                                    tool.description(),
                                    Schema.fromMap(tool.inputSchema()),
                                    mapModernAnnotations(tool.annotations())));
                        }
                    }
                    cursor = result.nextCursor();
                } while (cursor != null && !cursor.isBlank());
                return List.copyOf(defs);
            } catch (RuntimeException error) {
                throw new JiException(
                        JiException.Code.TOOL, "Failed to list tools from MCP server '" + config.name() + "'", error);
            }
        }

        @Override
        public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal) {
            if (signal != null) signal.throwIfCancelled();
            io.modelcontextprotocol.modern.McpSchema.CallToolResult raw;
            try {
                raw = client.tool(toolName)
                        .arguments(arguments == null ? Map.of() : arguments)
                        .call();
            } catch (RuntimeException error) {
                throw new JiException(
                        JiException.Code.TOOL,
                        "MCP tool '" + toolName + "' on '" + config.name() + "' failed: " + error.getMessage(),
                        error);
            }
            if (signal != null) signal.throwIfCancelled();
            if (raw == null) return new CallResult(List.of(), null, false);
            List<Content> blocks = new ArrayList<>();
            if (raw.content() != null) {
                for (io.modelcontextprotocol.modern.McpSchema.Content item : raw.content()) {
                    if (item instanceof io.modelcontextprotocol.modern.McpSchema.TextContent text) {
                        blocks.add(new Content.Text(text.text()));
                    } else if (item instanceof io.modelcontextprotocol.modern.McpSchema.ImageContent img) {
                        blocks.add(new Content.Image(img.data(), img.mimeType()));
                    } else if (item instanceof io.modelcontextprotocol.modern.McpSchema.EmbeddedResource er
                            && er.resource()
                                    instanceof io.modelcontextprotocol.modern.McpSchema.TextResourceContents trc) {
                        blocks.add(new Content.Text(trc.text()));
                    } else if (item != null) {
                        blocks.add(new Content.Text(item.toString()));
                    }
                }
            }
            Map<String, Object> structured = toStructuredMap(raw.structuredContent());
            return new CallResult(blocks, structured, Boolean.TRUE.equals(raw.isError()));
        }

        @Override
        public void close() {
            if (closeableTransport != null) closeQuietly(closeableTransport::close);
        }
    }

    private static Map<String, Object> toStructuredMap(Object value) {
        if (value == null) return null;
        return value instanceof Map<?, ?> ? JsonCodec.toMap(value) : Map.of("value", value);
    }

    private static AgentTool.Annotations mapLegacyAnnotations(McpSchema.ToolAnnotations a) {
        if (a == null) return AgentTool.Annotations.DEFAULT;
        return new AgentTool.Annotations(
                Boolean.TRUE.equals(a.readOnlyHint()),
                Boolean.TRUE.equals(a.destructiveHint()),
                Boolean.TRUE.equals(a.idempotentHint()),
                Boolean.TRUE.equals(a.openWorldHint()));
    }

    private static AgentTool.Annotations mapModernAnnotations(
            io.modelcontextprotocol.modern.McpSchema.ToolAnnotations a) {
        if (a == null) return AgentTool.Annotations.DEFAULT;
        return new AgentTool.Annotations(
                Boolean.TRUE.equals(a.readOnlyHint()),
                Boolean.TRUE.equals(a.destructiveHint()),
                Boolean.TRUE.equals(a.idempotentHint()),
                Boolean.TRUE.equals(a.openWorldHint()));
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

    @FunctionalInterface
    private interface QuietClose {
        void run() throws Exception;
    }

    private static void closeQuietly(QuietClose action) {
        try {
            action.run();
        } catch (Exception ignored) {
        }
    }

    private static final class OptionalVersion {
        static String resolve() {
            Package pkg = SdkMcpConnection.class.getPackage();
            String v = pkg != null ? pkg.getImplementationVersion() : null;
            return (v != null && !v.isBlank()) ? v : "dev";
        }
    }
}
