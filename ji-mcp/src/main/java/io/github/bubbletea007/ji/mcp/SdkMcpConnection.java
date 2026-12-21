package io.github.bubbletea007.ji.mcp;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int MAX_TOOL_PAGES = 100;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapper(MAPPER);
    private static final String CLIENT_VERSION = resolveVersion();

    private SdkMcpConnection() {}

    static McpConnection connect(McpConnection.ServerConfig config, CancellationToken signal) {
        Objects.requireNonNull(config, "config");
        CancellationToken cancel = signal == null ? CancellationToken.none() : signal;
        cancel.throwIfCancelled();
        return switch (config.protocol()) {
            case SESSION -> connectSession(config, cancel);
            case STATELESS -> connectStateless(config, cancel);
            case AUTO -> {
                try {
                    yield connectSession(config, cancel);
                } catch (JiException sessionErr) {
                    if (cancel.isCancelled() || !shouldFallbackToStateless(sessionErr)) {
                        throw sessionErr;
                    }
                    try {
                        yield connectStateless(config, cancel);
                    } catch (JiException statelessErr) {
                        sessionErr.addSuppressed(statelessErr);
                        throw sessionErr;
                    }
                }
            }
        };
    }

    /**
     * Narrow fallback heuristic for {@link McpConnection.Protocol#AUTO}: skip redundant stateless
     * retry on cancellation, auth failures (401/403), timeouts, or connection refusal.
     */
    static boolean shouldFallbackToStateless(Throwable error) {
        if (error instanceof JiException je && je.is(JiException.Code.ABORTED)) return false;
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof java.net.ConnectException
                    || cur instanceof java.net.UnknownHostException
                    || cur instanceof java.net.http.HttpConnectTimeoutException
                    || cur instanceof java.util.concurrent.TimeoutException) {
                return false;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("401")
                        || lower.contains("403")
                        || lower.contains("unauthorized")
                        || lower.contains("forbidden")
                        || lower.contains("connection refused")
                        || lower.contains("timed out")) {
                    return false;
                }
            }
        }
        return true;
    }

    private static McpConnection connectSession(McpConnection.ServerConfig config, CancellationToken cancel) {
        McpSyncClient client = null;
        try {
            McpSyncClient built = McpClient.sync(buildLegacyTransport(config))
                    .requestTimeout(config.timeout())
                    .clientInfo(McpSchema.Implementation.builder("ji-agent", CLIENT_VERSION)
                            .build())
                    .build();
            client = built;
            runCancellable(cancel, "initialize MCP server '" + config.name() + "'", () -> {
                built.initialize();
                return null;
            });
        } catch (JiException je) {
            if (client != null) closeQuietly(client::closeGracefully);
            throw je;
        } catch (RuntimeException error) {
            if (client != null) closeQuietly(client::closeGracefully);
            throw new JiException(
                    JiException.Code.TOOL, "Failed to initialize MCP server '" + config.name() + "'", error);
        }
        McpSyncClient live = client;
        return new Adapter(
                config.name(),
                cursor -> {
                    McpSchema.ListToolsResult r = cursor == null ? live.listTools() : live.listTools(cursor);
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
                    McpSchema.CallToolResult raw = live.callTool(McpSchema.CallToolRequest.builder(toolName)
                            .arguments(args)
                            .build());
                    if (raw == null) return new McpConnection.CallResult(List.of(), null, false);
                    return new McpConnection.CallResult(
                            mapLegacyContent(raw.content()),
                            toStructuredMap(raw.structuredContent()),
                            Boolean.TRUE.equals(raw.isError()));
                },
                live::closeGracefully);
    }

    private static McpConnection connectStateless(McpConnection.ServerConfig config, CancellationToken cancel) {
        io.modelcontextprotocol.modern.client.transport.McpClientTransport transport = null;
        io.modelcontextprotocol.modern.client.McpSyncClient client;
        try {
            transport = buildModernTransport(config);
            client = io.modelcontextprotocol.modern.client.McpClient.sync(transport)
                    .jsonMapper(JSON)
                    .clientInfo(
                            io.modelcontextprotocol.modern.McpSchema.Implementation.builder("ji-agent", CLIENT_VERSION)
                                    .build())
                    .roundTimeout(config.timeout())
                    .callTimeout(config.timeout())
                    .build();
            io.modelcontextprotocol.modern.client.McpSyncClient built = client;
            runCancellable(cancel, "discover stateless MCP server '" + config.name() + "'", () -> {
                built.discover();
                return null;
            });
        } catch (JiException je) {
            if (transport instanceof AutoCloseable c) closeQuietly(c::close);
            throw je;
        } catch (RuntimeException error) {
            if (transport instanceof AutoCloseable c) closeQuietly(c::close);
            throw new JiException(
                    JiException.Code.TOOL, "Failed to discover stateless MCP server '" + config.name() + "'", error);
        }
        io.modelcontextprotocol.modern.client.transport.McpClientTransport liveTransport = transport;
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
                liveTransport instanceof AutoCloseable c ? c::close : () -> {});
    }

    private static <T> T runCancellable(CancellationToken signal, String label, Supplier<T> action) {
        if (signal == null || signal == CancellationToken.none()) {
            try {
                return action.get();
            } catch (JiException e) {
                throw e;
            } catch (RuntimeException error) {
                throw new JiException(JiException.Code.TOOL, "Failed to " + label + ": " + error.getMessage(), error);
            }
        }
        signal.throwIfCancelled();
        try {
            return signal.runInterruptibly(action::get);
        } catch (JiException je) {
            if (signal.isCancelled() && je.code() == JiException.Code.ABORTED) {
                Throwable cause = je.getCause() != null ? je.getCause() : je;
                if (cause instanceof JiException nested && nested.code() == JiException.Code.ABORTED) {
                    throw nested;
                }
                throw new JiException(JiException.Code.ABORTED, "Cancelled while trying to " + label, cause);
            }
            throw je;
        } catch (RuntimeException error) {
            throw new JiException(JiException.Code.TOOL, "Failed to " + label + ": " + error.getMessage(), error);
        }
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

    private static final class Adapter implements McpConnection {
        private final String serverName;
        private final Function<String, Page> pageFetcher;
        private final ToolCaller caller;
        private final QuietClose closer;
        private final AtomicBoolean closed = new AtomicBoolean(false);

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
            return listTools(CancellationToken.none());
        }

        @Override
        public List<ToolDef> listTools(CancellationToken signal) {
            ensureOpen();
            CancellationToken cancel = signal == null ? CancellationToken.none() : signal;
            cancel.throwIfCancelled();
            List<ToolDef> defs = new ArrayList<>();
            Set<String> seenCursors = new HashSet<>();
            String cursor = null;
            int pages = 0;
            do {
                if (++pages > MAX_TOOL_PAGES) {
                    throw new JiException(
                            JiException.Code.TOOL,
                            "MCP server '" + serverName + "' exceeded maximum tool pagination limit (" + MAX_TOOL_PAGES
                                    + ")");
                }
                String currentCursor = cursor;
                Page page = runCancellable(
                        cancel,
                        "list tools from MCP server '" + serverName + "'",
                        () -> pageFetcher.apply(currentCursor));
                if (page == null) break;
                defs.addAll(page.tools());
                cursor = page.nextCursor();
                if (cursor != null && !cursor.isBlank() && !seenCursors.add(cursor)) {
                    throw new JiException(
                            JiException.Code.TOOL,
                            "MCP server '" + serverName + "' returned cyclic pagination cursor: " + cursor);
                }
            } while (cursor != null && !cursor.isBlank());
            return List.copyOf(defs);
        }

        @Override
        public CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal) {
            ensureOpen();
            Map<String, Object> args = arguments == null ? Map.of() : arguments;
            return runCancellable(
                    signal,
                    "invoke MCP tool '" + toolName + "' on server '" + serverName + "'",
                    () -> caller.call(toolName, args));
        }

        private void ensureOpen() {
            if (closed.get()) {
                throw new JiException(JiException.Code.TOOL, "MCP connection '" + serverName + "' is closed");
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                closeQuietly(closer);
            }
        }
    }

    private static List<Content> mapLegacyContent(List<McpSchema.Content> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Content> blocks = new ArrayList<>(raw.size());
        for (McpSchema.Content item : raw) {
            if (item == null) continue;
            if (item instanceof McpSchema.TextContent t) {
                blocks.add(new Content.Text(t.text()));
            } else if (item instanceof McpSchema.ImageContent img) {
                blocks.add(new Content.Image(img.data(), img.mimeType()));
            } else if (item instanceof McpSchema.EmbeddedResource er) {
                if (er.resource() instanceof McpSchema.TextResourceContents trc) {
                    blocks.add(new Content.Text(trc.text()));
                } else if (er.resource() instanceof McpSchema.BlobResourceContents brc) {
                    String mime = brc.mimeType() != null ? brc.mimeType() : "application/octet-stream";
                    if ("application/pdf".equalsIgnoreCase(mime)
                            && brc.blob() != null
                            && !brc.blob().isBlank()) {
                        blocks.add(new Content.Document(brc.blob(), mime, ""));
                    } else {
                        int len = brc.blob() != null ? brc.blob().length() : 0;
                        blocks.add(Content.text("[binary resource: " + mime + " (" + len + " base64 chars)]"));
                    }
                } else {
                    blocks.add(Content.text("[embedded resource]"));
                }
            } else if (item instanceof McpSchema.AudioContent audio) {
                blocks.add(Content.text("[audio content: " + audio.mimeType() + "]"));
            } else {
                blocks.add(Content.text(
                        "[unsupported MCP content: " + item.getClass().getSimpleName() + "]"));
            }
        }
        return blocks;
    }

    private static List<Content> mapModernContent(List<io.modelcontextprotocol.modern.McpSchema.Content> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Content> blocks = new ArrayList<>(raw.size());
        for (io.modelcontextprotocol.modern.McpSchema.Content item : raw) {
            if (item == null) continue;
            if (item instanceof io.modelcontextprotocol.modern.McpSchema.TextContent t) {
                blocks.add(new Content.Text(t.text()));
            } else if (item instanceof io.modelcontextprotocol.modern.McpSchema.ImageContent img) {
                blocks.add(new Content.Image(img.data(), img.mimeType()));
            } else if (item instanceof io.modelcontextprotocol.modern.McpSchema.EmbeddedResource er) {
                if (er.resource() instanceof io.modelcontextprotocol.modern.McpSchema.TextResourceContents trc) {
                    blocks.add(new Content.Text(trc.text()));
                } else if (er.resource() instanceof io.modelcontextprotocol.modern.McpSchema.BlobResourceContents brc) {
                    String mime = brc.mimeType() != null ? brc.mimeType() : "application/octet-stream";
                    if ("application/pdf".equalsIgnoreCase(mime)
                            && brc.blob() != null
                            && !brc.blob().isBlank()) {
                        blocks.add(new Content.Document(brc.blob(), mime, ""));
                    } else {
                        int len = brc.blob() != null ? brc.blob().length() : 0;
                        blocks.add(Content.text("[binary resource: " + mime + " (" + len + " base64 chars)]"));
                    }
                } else {
                    blocks.add(Content.text("[embedded resource]"));
                }
            } else if (item instanceof io.modelcontextprotocol.modern.McpSchema.AudioContent audio) {
                blocks.add(Content.text("[audio content: " + audio.mimeType() + "]"));
            } else {
                blocks.add(Content.text(
                        "[unsupported MCP content: " + item.getClass().getSimpleName() + "]"));
            }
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
                        .clientBuilder(HttpClient.newBuilder()
                                .connectTimeout(http.timeout())
                                .followRedirects(HttpClient.Redirect.NEVER))
                        .jsonMapper(JSON)
                        .requestBuilder(reqBuilder);
                if (http.headerSupplier() != null) {
                    tb.addHttpRequestCustomizer((builder, method, uri, body, ctx) -> {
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
                        .customizeClient(b -> b.followRedirects(HttpClient.Redirect.NEVER))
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
