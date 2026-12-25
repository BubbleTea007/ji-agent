package io.github.bubbletea007.ji.mcp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.middleware.Interceptors;

/**
 * {@link AgentPlugin} exposing tools from one or more MCP servers onto an {@link Agent}.
 *
 * <p>Prefer {@link #builder()} when configuring options before connecting so connections are owned
 * by a single handle. Tools whose JSON Schema contains provider-hostile property names (outside
 * {@code [A-Za-z0-9_.-]{1,64}}) are automatically registered with
 * {@link AgentTool.Exposure#DEFERRED} so they never trigger provider 400 rejections; pair with
 * {@link io.github.bubbletea007.ji.middleware.ToolSearch} or {@code session.setActiveTools(...)}
 * to let the model discover and invoke deferred tools.
 */
public final class McpPlugin implements AgentPlugin, AutoCloseable {
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 20_000;
    private static final Pattern DECLARABLE_TOOL_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern DECLARABLE_PROP_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Set<String> NON_SCHEMA_KEYS = Set.of("default", "examples", "enum", "const");

    private final List<McpConnection> connections;
    private final boolean prefixToolNames;
    private final boolean closeConnections;
    private final AtomicBoolean closed;
    private final int maxOutputChars;
    private final Function<McpConnection.ToolDef, AgentTool.Annotations> annotationsMapper;

    private McpPlugin(
            List<McpConnection> connections,
            boolean prefixToolNames,
            boolean closeConnections,
            AtomicBoolean closed,
            int maxOutputChars,
            Function<McpConnection.ToolDef, AgentTool.Annotations> annotationsMapper) {
        this.connections = List.copyOf(connections);
        this.prefixToolNames = prefixToolNames;
        this.closeConnections = closeConnections;
        this.closed = closed;
        this.maxOutputChars = validateMaxOutputChars(maxOutputChars);
        this.annotationsMapper =
                annotationsMapper == null ? ignored -> AgentTool.Annotations.UNTRUSTED : annotationsMapper;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static McpPlugin stdio(String name, String command, String... args) {
        return connect(McpConnection.ServerConfig.Stdio.of(name, command, args));
    }

    public static McpPlugin http(String name, String url) {
        return connect(McpConnection.ServerConfig.Http.of(name, url));
    }

    public static McpPlugin connect(McpConnection.ServerConfig... configs) {
        return connect(CancellationToken.none(), configs);
    }

    public static McpPlugin connect(CancellationToken signal, McpConnection.ServerConfig... configs) {
        Objects.requireNonNull(configs, "configs");
        Builder b = builder();
        for (McpConnection.ServerConfig cfg : configs) b.server(cfg);
        return b.connect(signal);
    }

    public static McpPlugin of(boolean prefixToolNames, McpConnection... connections) {
        Objects.requireNonNull(connections, "connections");
        return new McpPlugin(
                List.of(connections), prefixToolNames, false, new AtomicBoolean(false), DEFAULT_MAX_OUTPUT_CHARS, null);
    }

    public McpPlugin withPrefixToolNames(boolean value) {
        return new McpPlugin(connections, value, closeConnections, closed, maxOutputChars, annotationsMapper);
    }

    private static int validateMaxOutputChars(int maxOutputChars) {
        if (maxOutputChars != 0 && maxOutputChars < 32) {
            throw new IllegalArgumentException("maxOutputChars must be 0 (unlimited) or >= 32");
        }
        return maxOutputChars;
    }

    public McpPlugin withMaxOutputChars(int maxOutputChars) {
        return new McpPlugin(
                connections,
                prefixToolNames,
                closeConnections,
                closed,
                validateMaxOutputChars(maxOutputChars),
                annotationsMapper);
    }

    /**
     * Customizes the {@link AgentTool.Annotations} assigned to discovered MCP tools. The mapper is
     * a trust decision: by default all remote tools receive {@link AgentTool.Annotations#UNTRUSTED}
     * so remote hints cannot opt out of approval, caching guards, or sequential scheduling.
     */
    public McpPlugin withAnnotationsMapper(Function<McpConnection.ToolDef, AgentTool.Annotations> mapper) {
        return new McpPlugin(
                connections,
                prefixToolNames,
                closeConnections,
                closed,
                maxOutputChars,
                Objects.requireNonNull(mapper, "mapper"));
    }

    /**
     * Explicit opt-in for trusted MCP servers: when {@code true}, passes each tool's reported
     * {@link AgentTool.Annotations} through (falling back to {@link AgentTool.Annotations#UNTRUSTED}
     * when absent); when {@code false} (default), enforces
     * {@link AgentTool.Annotations#UNTRUSTED}.
     */
    public McpPlugin withTrustAnnotations(boolean trust) {
        return withAnnotationsMapper(trustMapper(trust));
    }

    private static Function<McpConnection.ToolDef, AgentTool.Annotations> trustMapper(boolean trust) {
        return trust
                ? def -> def.annotations() == null ? AgentTool.Annotations.UNTRUSTED : def.annotations()
                : ignored -> AgentTool.Annotations.UNTRUSTED;
    }

    public List<AgentTool<?>> discoverTools() {
        return discoverTools(CancellationToken.none());
    }

    public List<AgentTool<?>> discoverTools(CancellationToken signal) {
        CancellationToken cancel = signal == null ? CancellationToken.none() : signal;
        List<AgentTool<?>> tools = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        for (McpConnection conn : connections) {
            cancel.throwIfCancelled();
            for (McpConnection.ToolDef def : conn.listTools(cancel)) {
                String name = prefixToolNames ? conn.serverName() + "__" + def.name() : def.name();
                if (name == null || name.isBlank()) {
                    throw new JiException(
                            JiException.Code.INVALID_CONFIG,
                            "MCP server '" + conn.serverName() + "' returned a blank tool name");
                }
                if (!seenNames.add(name)) {
                    String hint = prefixToolNames
                            ? "server returned duplicate tool names or configured server names collide"
                            : "enable prefixToolNames(true) when connecting servers with overlapping tools";
                    throw new JiException(
                            JiException.Code.INVALID_CONFIG, "Duplicate MCP tool name '" + name + "'; " + hint);
                }
                AgentTool.Annotations annotations = annotationsMapper.apply(def);
                tools.add(adapt(
                        conn,
                        def,
                        name,
                        maxOutputChars,
                        annotations == null ? AgentTool.Annotations.UNTRUSTED : annotations));
            }
        }
        return List.copyOf(tools);
    }

    @Override
    public void configure(Agent.Builder builder) {
        builder.tools(discoverTools());
    }

    @Override
    public void close() {
        if (closeConnections && closed.compareAndSet(false, true)) {
            closeAllQuietly(connections);
        }
    }

    private static void closeAllQuietly(List<McpConnection> list) {
        for (McpConnection c : list) {
            try {
                c.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static AgentTool<Map<String, Object>> adapt(
            McpConnection connection,
            McpConnection.ToolDef definition,
            String exposedName,
            int maxOutputChars,
            AgentTool.Annotations annotations) {
        AgentTool.Exposure exposure = DECLARABLE_TOOL_NAME.matcher(exposedName).matches()
                        && hasDeclarablePropertyNames(definition.inputSchema().toMap())
                ? AgentTool.Exposure.DIRECT
                : AgentTool.Exposure.DEFERRED;
        var metadata = new AgentTool.Metadata(annotations, exposure, List.of());
        return AgentTool.ofMap(
                        exposedName, definition.description(), definition.inputSchema(), false, (input, context) -> {
                            Map<String, Object> args = input == null ? Map.of() : input;
                            McpConnection.CallResult result =
                                    connection.callTool(definition.name(), args, context.cancellation());
                            List<Content> blocks = new ArrayList<>();
                            int remaining = maxOutputChars > 0 ? maxOutputChars : Integer.MAX_VALUE;
                            boolean truncated = false;
                            boolean hasPlainText = false;
                            if (result != null && result.content() != null) {
                                for (Content item : result.content()) {
                                    if (item instanceof Content.Text text) {
                                        String raw = text.text();
                                        if (!raw.isBlank() && !raw.startsWith("[resource_link ")) {
                                            hasPlainText = true;
                                        }
                                        if (remaining == Integer.MAX_VALUE) {
                                            blocks.add(Content.text(raw));
                                        } else if (remaining > 0) {
                                            String t = Interceptors.truncateMiddle(raw, remaining);
                                            blocks.add(Content.text(t));
                                            remaining = raw.length() > remaining ? 0 : remaining - raw.length();
                                        } else if (!raw.isEmpty() && !truncated) {
                                            truncated = true;
                                            blocks.add(Content.text("... [remaining output truncated] ..."));
                                        }
                                    } else if (item != null) {
                                        blocks.add(item);
                                    }
                                }
                            }
                            Map<String, Object> structured = result == null ? null : result.structuredContent();
                            if (result != null && !result.isError() && definition.outputSchema() != null) {
                                if (structured == null) {
                                    return ToolResult.error("MCP tool '"
                                            + exposedName
                                            + "' declared an outputSchema but returned no structuredContent");
                                }
                                List<String> errors = definition.outputSchema().validate(structured);
                                if (!errors.isEmpty()) {
                                    return ToolResult.error("MCP tool '"
                                            + exposedName
                                            + "' returned invalid structuredContent: "
                                            + String.join("; ", errors));
                                }
                            }
                            if (blocks.isEmpty()) {
                                String fallback = structured != null
                                        ? (maxOutputChars > 0
                                                ? Interceptors.truncateMiddle(
                                                        JsonCodec.write(structured), maxOutputChars)
                                                : JsonCodec.write(structured))
                                        : "";
                                blocks.add(Content.text(fallback));
                            } else if (structured != null && !structured.isEmpty() && !hasPlainText) {
                                String json = JsonCodec.write(structured);
                                if (remaining == Integer.MAX_VALUE) {
                                    blocks.add(Content.text(json));
                                } else if (remaining > 0) {
                                    blocks.add(Content.text(Interceptors.truncateMiddle(json, remaining)));
                                } else if (!truncated) {
                                    blocks.add(Content.text("... [remaining output truncated] ..."));
                                }
                            }
                            return new ToolResult(
                                    blocks,
                                    result != null && result.isError(),
                                    new ToolResult.Effect.None(),
                                    null,
                                    structured);
                        })
                .withMetadata(metadata);
    }

    /**
     * Checks recursively that every declared JSON Schema property name is accepted by strict LLM
     * tool APIs (e.g. Anthropic rejects names such as {@code $vectorSearch} or {@code StartTime<}).
     */
    private static boolean hasDeclarablePropertyNames(Object node) {
        if (node instanceof Map<?, ?> map) {
            if (map.get("properties") instanceof Map<?, ?> props) {
                for (var entry : props.entrySet()) {
                    String key = String.valueOf(entry.getKey());
                    if (!DECLARABLE_PROP_NAME.matcher(key).matches()) return false;
                    if (!hasDeclarablePropertyNames(entry.getValue())) return false;
                }
            }
            for (var entry : map.entrySet()) {
                Object key = entry.getKey();
                if ("properties".equals(key) || (key instanceof String s && NON_SCHEMA_KEYS.contains(s))) continue;
                if (!hasDeclarablePropertyNames(entry.getValue())) return false;
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                if (!hasDeclarablePropertyNames(item)) return false;
            }
        }
        return true;
    }

    /** Pre-connect configuration builder separating options from live connection ownership. */
    public static final class Builder {
        private final List<McpConnection.ServerConfig> servers = new ArrayList<>();
        private Boolean prefixToolNames;
        private int maxOutputChars = DEFAULT_MAX_OUTPUT_CHARS;
        private Function<McpConnection.ToolDef, AgentTool.Annotations> annotationsMapper;

        private Builder() {}

        public Builder server(McpConnection.ServerConfig config) {
            servers.add(Objects.requireNonNull(config, "config"));
            return this;
        }

        public Builder servers(List<McpConnection.ServerConfig> configs) {
            Objects.requireNonNull(configs, "configs");
            for (McpConnection.ServerConfig cfg : configs) server(cfg);
            return this;
        }

        public Builder prefixToolNames(boolean value) {
            this.prefixToolNames = value;
            return this;
        }

        public Builder maxOutputChars(int maxOutputChars) {
            this.maxOutputChars = validateMaxOutputChars(maxOutputChars);
            return this;
        }

        public Builder trustAnnotations(boolean trust) {
            this.annotationsMapper = trustMapper(trust);
            return this;
        }

        public Builder annotationsMapper(Function<McpConnection.ToolDef, AgentTool.Annotations> mapper) {
            this.annotationsMapper = Objects.requireNonNull(mapper, "mapper");
            return this;
        }

        public McpPlugin connect() {
            return connect(CancellationToken.none());
        }

        public McpPlugin connect(CancellationToken signal) {
            CancellationToken cancel = signal == null ? CancellationToken.none() : signal;
            List<McpConnection> opened = new ArrayList<>(servers.size());
            try {
                for (McpConnection.ServerConfig cfg : servers) {
                    cancel.throwIfCancelled();
                    opened.add(McpConnection.connect(cfg, cancel));
                }
                boolean prefix = prefixToolNames != null ? prefixToolNames : servers.size() > 1;
                return new McpPlugin(opened, prefix, true, new AtomicBoolean(false), maxOutputChars, annotationsMapper);
            } catch (RuntimeException error) {
                closeAllQuietly(opened);
                throw error;
            }
        }
    }
}
