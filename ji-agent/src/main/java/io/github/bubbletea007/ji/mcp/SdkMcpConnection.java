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
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

import tools.jackson.databind.json.JsonMapper;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.AgentTool;

/** Package-private {@link McpConnection} backed by the official Java MCP SDK. */
final class SdkMcpConnection implements McpConnection {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapper(MAPPER);
    private static final String CLIENT_VERSION = OptionalVersion.resolve();

    private final ServerConfig config;
    private final McpSyncClient client;

    private SdkMcpConnection(ServerConfig config, McpSyncClient client) {
        this.config = config;
        this.client = client;
    }

    static SdkMcpConnection connect(ServerConfig config) {
        Objects.requireNonNull(config, "config");
        McpSyncClient client = McpClient.sync(buildTransport(config))
                .requestTimeout(config.timeout())
                .clientInfo(new McpSchema.Implementation("ji-agent", CLIENT_VERSION))
                .build();
        try {
            client.initialize();
        } catch (RuntimeException error) {
            try {
                client.closeGracefully();
            } catch (RuntimeException ignored) {
            }
            throw new JiException(
                    JiException.Code.TOOL, "Failed to initialize MCP server '" + config.name() + "'", error);
        }
        return new SdkMcpConnection(config, client);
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
                                mapAnnotations(tool.annotations())));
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
        Map<String, Object> structured =
                raw.structuredContent() == null ? null : JsonCodec.toMap(raw.structuredContent());
        return new CallResult(blocks, structured, Boolean.TRUE.equals(raw.isError()));
    }

    @Override
    public void close() {
        try {
            client.closeGracefully();
        } catch (RuntimeException ignored) {
        }
    }

    private static AgentTool.Annotations mapAnnotations(McpSchema.ToolAnnotations a) {
        if (a == null) return AgentTool.Annotations.DEFAULT;
        return new AgentTool.Annotations(
                Boolean.TRUE.equals(a.readOnlyHint()),
                Boolean.TRUE.equals(a.destructiveHint()),
                Boolean.TRUE.equals(a.idempotentHint()),
                Boolean.TRUE.equals(a.openWorldHint()));
    }

    private static McpClientTransport buildTransport(ServerConfig config) {
        return switch (config) {
            case ServerConfig.Stdio stdio -> {
                ServerParameters.Builder params =
                        ServerParameters.builder(stdio.command()).args(stdio.args());
                if (!stdio.env().isEmpty()) params.env(stdio.env());
                yield new StdioClientTransport(params.build(), JSON);
            }
            case ServerConfig.Http http -> {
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

    private static final class OptionalVersion {
        static String resolve() {
            Package pkg = SdkMcpConnection.class.getPackage();
            String v = pkg != null ? pkg.getImplementationVersion() : null;
            return (v != null && !v.isBlank()) ? v : "dev";
        }
    }
}
