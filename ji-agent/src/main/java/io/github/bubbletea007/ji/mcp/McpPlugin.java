package io.github.bubbletea007.ji.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

/** {@link AgentPlugin} exposing tools from one or more MCP servers onto an {@link Agent}. */
public final class McpPlugin implements AgentPlugin, AutoCloseable {
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 20_000;
    private static final Pattern DECLARABLE_PROP_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private final List<McpConnection> connections;
    private final boolean prefixToolNames;
    private final boolean closeConnections;
    private final int maxOutputChars;

    private McpPlugin(
            List<McpConnection> connections, boolean prefixToolNames, boolean closeConnections, int maxOutputChars) {
        this.connections = List.copyOf(connections);
        this.prefixToolNames = prefixToolNames;
        this.closeConnections = closeConnections;
        this.maxOutputChars = maxOutputChars;
    }

    public static McpPlugin stdio(String name, String command, String... args) {
        return connect(McpConnection.ServerConfig.Stdio.of(name, command, args));
    }

    public static McpPlugin http(String name, String url) {
        return connect(McpConnection.ServerConfig.Http.of(name, url));
    }

    public static McpPlugin connect(McpConnection.ServerConfig... configs) {
        List<McpConnection> opened = new ArrayList<>();
        try {
            for (McpConnection.ServerConfig cfg : configs) opened.add(McpConnection.connect(cfg));
            return new McpPlugin(opened, configs.length > 1, true, DEFAULT_MAX_OUTPUT_CHARS);
        } catch (RuntimeException error) {
            closeAllQuietly(opened);
            throw error;
        }
    }

    public static McpPlugin of(boolean prefixToolNames, McpConnection... connections) {
        Objects.requireNonNull(connections, "connections");
        return new McpPlugin(List.of(connections), prefixToolNames, false, DEFAULT_MAX_OUTPUT_CHARS);
    }

    public McpPlugin prefixToolNames(boolean value) {
        return new McpPlugin(connections, value, closeConnections, maxOutputChars);
    }

    public McpPlugin withMaxOutputChars(int maxOutputChars) {
        return new McpPlugin(connections, prefixToolNames, closeConnections, maxOutputChars);
    }

    public List<AgentTool<?>> discoverTools() {
        List<AgentTool<?>> tools = new ArrayList<>();
        for (McpConnection conn : connections) {
            for (McpConnection.ToolDef def : conn.listTools()) {
                String name = prefixToolNames ? conn.serverName() + "__" + def.name() : def.name();
                tools.add(adapt(conn, def, name, maxOutputChars));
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
        if (closeConnections) closeAllQuietly(connections);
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
            McpConnection connection, McpConnection.ToolDef definition, String exposedName, int maxOutputChars) {
        String name = (exposedName == null || exposedName.isBlank()) ? definition.name() : exposedName;
        AgentTool.Exposure exposure =
                hasDeclarablePropertyNames(definition.inputSchema().toMap())
                        ? AgentTool.Exposure.DIRECT
                        : AgentTool.Exposure.DEFERRED;
        var metadata = new AgentTool.Metadata(definition.annotations(), exposure, List.of());
        return AgentTool.ofMap(name, definition.description(), definition.inputSchema(), false, (input, context) -> {
                    Map<String, Object> args = input == null ? Map.of() : input;
                    McpConnection.CallResult result =
                            connection.callTool(definition.name(), args, context.cancellation());
                    List<Content> blocks = new ArrayList<>();
                    int remaining = maxOutputChars > 0 ? maxOutputChars : Integer.MAX_VALUE;
                    boolean truncated = false;
                    if (result != null && result.content() != null) {
                        for (Content item : result.content()) {
                            if (item instanceof Content.Text text) {
                                String raw = text.text();
                                if (remaining == Integer.MAX_VALUE) {
                                    blocks.add(Content.text(raw));
                                } else if (remaining > 0) {
                                    String t = truncateMiddle(raw, remaining);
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
                    if (blocks.isEmpty()) {
                        String fallback =
                                structured != null ? truncateMiddle(JsonCodec.write(structured), maxOutputChars) : "";
                        blocks.add(Content.text(fallback));
                    }
                    return new ToolResult(blocks, result != null && result.isError(), false, null, structured);
                })
                .withMetadata(metadata);
    }

    private static String truncateMiddle(String text, int maxChars) {
        if (text == null) return "";
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        int omitted = text.length() - maxChars;
        int head = maxChars / 2;
        return text.substring(0, head)
                + "\n... [truncated "
                + omitted
                + " chars] ...\n"
                + text.substring(text.length() - (maxChars - head));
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
                if ("properties".equals(entry.getKey())) continue;
                if (!hasDeclarablePropertyNames(entry.getValue())) return false;
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                if (!hasDeclarablePropertyNames(item)) return false;
            }
        }
        return true;
    }
}
