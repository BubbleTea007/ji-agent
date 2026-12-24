package io.github.bubbletea007.ji.acp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

/** Pure ACP v1 wire-schema codec mapping between {@code ji-agent} types and JSON-RPC payloads. */
final class AcpCodec {
    static final int PROTOCOL_VERSION = 1;
    static final String CONFIG_MODEL = "model";
    static final String CONFIG_THOUGHT_LEVEL = "thought_level";

    private AcpCodec() {}

    static List<Content> decodePromptBlocks(List<?> rawBlocks) {
        if (rawBlocks == null || rawBlocks.isEmpty()) return List.of();
        List<Content> out = new ArrayList<>(rawBlocks.size());
        for (Object item : rawBlocks) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String type = str(m.get("type"));
            if (type == null) continue;
            switch (type) {
                case "text" -> {
                    String text = str(m.get("text"));
                    if (text != null) out.add(Content.text(text));
                }
                case "image" -> {
                    String data = str(m.get("data"));
                    String mime = str(m.get("mimeType"));
                    if (data != null && mime != null) out.add(Content.image(data, mime));
                }
                case "resource" -> {
                    if (m.get("resource") instanceof Map<?, ?> res) {
                        String text = str(res.get("text"));
                        if (text != null) {
                            String uri = str(res.get("uri"));
                            out.add(Content.text((uri != null ? "[Resource: " + uri + "]\n" : "") + text));
                        }
                    }
                }
                case "resource_link" -> {
                    String uri = str(m.get("uri"));
                    if (uri != null) {
                        String name = str(m.get("name"));
                        String desc = str(m.get("description"));
                        StringBuilder sb = new StringBuilder("[Resource Link");
                        if (name != null) sb.append(' ').append(name);
                        sb.append(": ").append(uri).append(']');
                        if (desc != null && !desc.isBlank()) sb.append(' ').append(desc);
                        out.add(Content.text(sb.toString()));
                    }
                }
                default -> {}
            }
        }
        return List.copyOf(out);
    }

    static List<AcpClient.McpServerSpec> decodeMcpServers(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<AcpClient.McpServerSpec> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String name = str(m.get("name"));
            if (name == null) continue;
            String type = str(m.get("type"));
            if ("http".equals(type) || "sse".equals(type)) {
                out.add(new AcpClient.McpServerSpec(
                        type,
                        name,
                        null,
                        List.of(),
                        Map.of(),
                        str(m.get("url")),
                        decodeNameValuePairs(m.get("headers"))));
            } else {
                out.add(new AcpClient.McpServerSpec(
                        "stdio",
                        name,
                        str(m.get("command")),
                        decodeStringList(m.get("args")),
                        decodeNameValuePairs(m.get("env")),
                        null,
                        Map.of()));
            }
        }
        return List.copyOf(out);
    }

    static AcpClient.Capabilities decodeClientCapabilities(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return AcpClient.Capabilities.EMPTY;
        boolean readTextFile = raw.get("fs") instanceof Map<?, ?> fs && Boolean.TRUE.equals(fs.get("readTextFile"));
        boolean writeTextFile = raw.get("fs") instanceof Map<?, ?> fs && Boolean.TRUE.equals(fs.get("writeTextFile"));
        return new AcpClient.Capabilities(readTextFile, writeTextFile, Boolean.TRUE.equals(raw.get("terminal")));
    }

    static AcpClient.ClientInfo decodeClientInfo(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return null;
        String name = str(raw.get("name"));
        String version = str(raw.get("version"));
        if (name == null && version == null) return null;
        return new AcpClient.ClientInfo(
                name == null ? "" : name, version == null ? "" : version, str(raw.get("title")));
    }

    static Map<String, Object> encodeEventUpdate(AgentEvent event, Agent agent) {
        if (event instanceof AgentEvent.MessageUpdate u) {
            if (u.delta() instanceof AssistantEvent.TextDelta(String text) && !text.isEmpty()) {
                return chunkUpdate("agent_message_chunk", Content.text(text));
            }
            if (u.delta() instanceof AssistantEvent.ThinkingDelta(String thinking) && !thinking.isEmpty()) {
                return chunkUpdate("agent_thought_chunk", Content.text(thinking));
            }
            return null;
        }
        if (event instanceof AgentEvent.ToolExecutionStart start) return toolCallStartUpdate(start.toolCall(), agent);
        if (event instanceof AgentEvent.ToolExecutionProgress p) {
            return toolCallUpdate(p.toolCall().id(), "in_progress", p.update(), null);
        }
        if (event instanceof AgentEvent.ToolExecutionEnd end) {
            String status = end.result().isError() ? "failed" : "completed";
            Map<String, Object> diff = !end.result().isError() ? extractDiff(end.toolCall(), agent) : null;
            return toolCallUpdate(end.toolCall().id(), status, end.result(), diff);
        }
        return null;
    }

    static void replayHistory(List<Message> messages, Agent agent, Consumer<Map<String, Object>> sendUpdate) {
        for (Message message : messages) {
            switch (message) {
                case Message.System ignored -> {}
                case Message.User user -> {
                    for (Content block : user.content()) {
                        Map<String, Object> encoded = encodeContentBlock(block);
                        if (encoded != null) sendUpdate.accept(chunkUpdate("user_message_chunk", encoded));
                    }
                }
                case Message.Assistant assistant -> {
                    for (Content block : assistant.content()) {
                        if (block instanceof Content.Thinking t && !t.thinking().isEmpty()) {
                            sendUpdate.accept(chunkUpdate("agent_thought_chunk", Content.text(t.thinking())));
                        } else if (block instanceof Content.Text t && !t.text().isEmpty()) {
                            sendUpdate.accept(chunkUpdate("agent_message_chunk", t));
                        } else if (block instanceof Content.ToolCall tc) {
                            sendUpdate.accept(toolCallStartUpdate(tc, agent));
                        }
                    }
                }
                case Message.ToolResult tr ->
                    sendUpdate.accept(toolCallUpdate(
                            tr.toolCallId(),
                            tr.isError() ? "failed" : "completed",
                            new ToolResult(tr.content(), tr.isError(), new ToolResult.Effect.None(), null, null),
                            null));
            }
        }
    }

    static List<Map<String, Object>> buildConfigOptions(
            AgentSession session, ModelRegistry registry, boolean exposeThinkingLevels) {
        List<Map<String, Object>> options = new ArrayList<>();
        if (registry != null && !registry.list().isEmpty()) {
            ChatModel current = session.model();
            String currentKey = ModelRegistry.canonicalKey(
                    current.info().provider(), current.info().id());
            List<Map<String, Object>> choices = new ArrayList<>();
            boolean currentIncluded = false;
            for (ChatModel candidate : registry.list()) {
                ModelInfo info = candidate.info();
                String key = ModelRegistry.canonicalKey(info.provider(), info.id());
                if (key.equals(currentKey)) currentIncluded = true;
                choices.add(selectOption(key, info.id(), info.provider()));
            }
            if (!currentIncluded) {
                choices.addFirst(selectOption(
                        currentKey, current.info().id(), current.info().provider()));
            }
            options.add(JsonCodec.obj(
                    "id",
                    CONFIG_MODEL,
                    "name",
                    "Model",
                    "category",
                    "model",
                    "type",
                    "select",
                    "currentValue",
                    currentKey,
                    "options",
                    choices));
        }
        if (exposeThinkingLevels) {
            List<Map<String, Object>> levels = new ArrayList<>();
            for (ThinkingLevel level : ThinkingLevel.values()) {
                levels.add(selectOption(level.json(), capitalize(level.json()), null));
            }
            ThinkingLevel cur = session.thinkingLevel() != null ? session.thinkingLevel() : ThinkingLevel.OFF;
            options.add(JsonCodec.obj(
                    "id",
                    CONFIG_THOUGHT_LEVEL,
                    "name",
                    "Thinking Level",
                    "category",
                    "thought_level",
                    "type",
                    "select",
                    "currentValue",
                    cur.json(),
                    "options",
                    levels));
        }
        return options;
    }

    static Map<String, Object> configOptionUpdate(List<Map<String, Object>> configOptions) {
        return JsonCodec.obj("sessionUpdate", "config_option_update", "configOptions", configOptions);
    }

    static Map<String, Object> usageUpdate(long used, long size) {
        return JsonCodec.obj("sessionUpdate", "usage_update", "used", used, "size", size);
    }

    static Map<String, Object> availableCommandsUpdate(List<AcpServer.SlashCommand> commands) {
        List<Map<String, Object>> encoded = commands.stream()
                .map(cmd -> JsonCodec.obj(
                        "name",
                        cmd.name(),
                        "description",
                        cmd.description(),
                        "input",
                        (cmd.inputHint() != null && !cmd.inputHint().isBlank())
                                ? Map.of("hint", cmd.inputHint())
                                : null))
                .toList();
        return JsonCodec.obj("sessionUpdate", "available_commands_update", "availableCommands", encoded);
    }

    static Map<String, Object> planUpdate(List<AcpClient.PlanEntry> entries) {
        List<Map<String, Object>> encoded = entries.stream()
                .map(e -> JsonCodec.obj(
                        "content", e.content(),
                        "priority", e.priority().wire(),
                        "status", e.status().wire()))
                .toList();
        return JsonCodec.obj("sessionUpdate", "plan", "entries", encoded);
    }

    static Map<String, Object> textChunkUpdate(String sessionUpdate, String text) {
        return chunkUpdate(sessionUpdate, Content.text(text));
    }

    static String encodeStopReason(StopReason reason) {
        if (reason == null) return "end_turn";
        return switch (reason) {
            case STOP -> "end_turn";
            case LENGTH -> "max_tokens";
            case TOOL_USE -> "max_turn_requests";
            case ABORTED -> "cancelled";
            case REFUSAL, ERROR -> "refusal";
        };
    }

    static String inferToolKind(String toolName, AgentTool.Annotations annotations) {
        Set<String> tokens = splitNameTokens(toolName);
        if (containsAny(tokens, "bash", "exec", "execute", "shell", "run", "cmd", "terminal")) return "execute";
        if (containsAny(tokens, "grep", "find", "search", "glob", "ls", "list")) return "search";
        if (containsAny(tokens, "fetch", "http", "web", "curl")) return "fetch";
        if (annotations != null && annotations.readOnly()) return "read";
        if (containsAny(tokens, "delete", "remove", "rm", "unlink")) return "delete";
        if (containsAny(tokens, "move", "mv", "rename")) return "move";
        if (containsAny(tokens, "edit", "write", "patch", "create", "update")) return "edit";
        if (containsAny(tokens, "read", "view", "cat", "get")) return "read";
        if (annotations != null) {
            if (annotations.destructive()) return "edit";
            if (annotations.openWorld()) return "fetch";
        }
        return "other";
    }

    private static Set<String> splitNameTokens(String name) {
        if (name == null || name.isBlank()) return Set.of();
        String spaced = name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
        String[] parts = spaced.split("[^a-z0-9]+");
        Set<String> set = new HashSet<>();
        for (String p : parts) if (!p.isEmpty()) set.add(p);
        return set;
    }

    private static boolean containsAny(Set<String> tokens, String... candidates) {
        for (String c : candidates) {
            if (tokens.contains(c)) return true;
        }
        return false;
    }

    static long lastTurnContextTokens(List<Message> newMessages) {
        if (newMessages == null) return 0;
        for (int i = newMessages.size() - 1; i >= 0; i--) {
            if (newMessages.get(i) instanceof Message.Assistant a && a.usage().totalTokens() > 0) {
                return a.usage().totalTokens();
            }
        }
        return 0;
    }

    static String formatToolTitle(String toolName, Map<String, Object> args) {
        if (args != null && !args.isEmpty()) {
            for (String key : List.of("path", "file", "command", "pattern", "query", "url")) {
                if (args.get(key) instanceof String s && !s.isBlank()) {
                    return toolName + " " + (s.length() > 80 ? s.substring(0, 77) + "..." : s);
                }
            }
        }
        return toolName;
    }

    private static Map<String, Object> toolCallStartUpdate(Content.ToolCall tc, Agent agent) {
        List<Map<String, Object>> locations = tc.arguments().isEmpty() ? List.of() : extractLocations(tc.arguments());
        return JsonCodec.obj(
                "sessionUpdate",
                "tool_call",
                "toolCallId",
                tc.id(),
                "title",
                formatToolTitle(tc.name(), tc.arguments()),
                "name",
                tc.name(),
                "kind",
                inferToolKind(tc.name(), findAnnotations(agent, tc.name())),
                "status",
                "in_progress",
                "rawInput",
                tc.arguments().isEmpty() ? null : tc.arguments(),
                "locations",
                locations.isEmpty() ? null : locations);
    }

    private static Map<String, Object> toolCallUpdate(
            String toolCallId, String status, ToolResult result, Map<String, Object> diffBlock) {
        List<Map<String, Object>> content = new ArrayList<>();
        Object rawOutput = null;
        if (result != null) {
            if (diffBlock != null) content.add(diffBlock);
            content.addAll(encodeToolCallContent(result.content()));
            rawOutput = safeRawOutput(result);
        }
        return JsonCodec.obj(
                "sessionUpdate", "tool_call_update",
                "toolCallId", toolCallId,
                "status", status,
                "content", content.isEmpty() ? null : content,
                "rawOutput", rawOutput);
    }

    private static Object safeRawOutput(ToolResult result) {
        Object details = result.details();
        if (details == null) return result.text();
        if (details instanceof String || details instanceof Number || details instanceof Boolean) return details;
        try {
            JsonCodec.write(details);
            return details;
        } catch (RuntimeException ignored) {
            return result.text();
        }
    }

    private static Map<String, Object> extractDiff(Content.ToolCall tc, Agent agent) {
        Map<String, Object> args = tc.arguments();
        String path = str(args.get("path"));
        if (path == null || path.isBlank()) return null;
        String oldText = firstString(args, "oldText", "old_text");
        String newText = firstString(args, "newText", "new_text");
        if (newText == null && "edit".equals(inferToolKind(tc.name(), findAnnotations(agent, tc.name())))) {
            newText = str(args.get("content"));
        }
        return newText == null
                ? null
                : JsonCodec.obj("type", "diff", "path", path, "oldText", oldText, "newText", newText);
    }

    private static String firstString(Map<String, Object> map, String firstKey, String secondKey) {
        String v = str(map.get(firstKey));
        return v != null ? v : str(map.get(secondKey));
    }

    private static List<Map<String, Object>> encodeToolCallContent(List<Content> blocks) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Content block : blocks) {
            Map<String, Object> encoded = encodeContentBlock(block);
            if (encoded != null) out.add(JsonCodec.obj("type", "content", "content", encoded));
        }
        return out;
    }

    private static Map<String, Object> chunkUpdate(String sessionUpdate, Content block) {
        return chunkUpdate(sessionUpdate, encodeContentBlock(block));
    }

    private static Map<String, Object> chunkUpdate(String sessionUpdate, Map<String, Object> encodedContent) {
        return JsonCodec.obj("sessionUpdate", sessionUpdate, "content", encodedContent);
    }

    private static Map<String, Object> encodeContentBlock(Content block) {
        if (block instanceof Content.Text t) return JsonCodec.obj("type", "text", "text", t.text());
        if (block instanceof Content.Image img) {
            return JsonCodec.obj("type", "image", "data", img.data(), "mimeType", img.mimeType());
        }
        return null;
    }

    private static List<Map<String, Object>> extractLocations(Map<String, Object> args) {
        if (!(args.get("path") instanceof String path) || path.isBlank()) return List.of();
        Object lineObj = args.get("line") instanceof Number ? args.get("line") : args.get("offset");
        Integer line = lineObj instanceof Number n && n.intValue() >= 0 ? n.intValue() : null;
        return List.of(JsonCodec.obj("path", path, "line", line));
    }

    private static AgentTool.Annotations findAnnotations(Agent agent, String toolName) {
        if (agent == null || toolName == null) return AgentTool.Annotations.DEFAULT;
        for (AgentTool<?> tool : agent.tools()) {
            if (tool.name().equals(toolName)) return tool.metadata().annotations();
        }
        return AgentTool.Annotations.DEFAULT;
    }

    private static Map<String, Object> selectOption(String value, String name, String description) {
        return JsonCodec.obj(
                "value", value,
                "name", name,
                "description", (description != null && !description.isBlank()) ? description : null);
    }

    private static Map<String, String> decodeNameValuePairs(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                String k = str(m.get("name"));
                String v = str(m.get("value"));
                if (k != null && v != null) out.put(k, v);
            }
        }
        return Map.copyOf(out);
    }

    static List<String> decodeStringList(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) if (item != null) out.add(String.valueOf(item));
        return List.copyOf(out);
    }

    static String str(Object v) {
        return v instanceof String s ? s : null;
    }

    private static String capitalize(String s) {
        return (s == null || s.isEmpty()) ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
