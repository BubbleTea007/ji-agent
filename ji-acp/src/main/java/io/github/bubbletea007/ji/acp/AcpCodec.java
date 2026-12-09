package io.github.bubbletea007.ji.acp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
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
                        String uri = str(res.get("uri"));
                        String text = str(res.get("text"));
                        if (text != null) {
                            String prefix = uri != null ? "[Resource: " + uri + "]\n" : "";
                            out.add(Content.text(prefix + text));
                        }
                    }
                }
                case "resource_link" -> {
                    String uri = str(m.get("uri"));
                    String name = str(m.get("name"));
                    String desc = str(m.get("description"));
                    if (uri != null) {
                        StringBuilder sb = new StringBuilder("[Resource Link");
                        if (name != null) sb.append(' ').append(name);
                        sb.append(": ").append(uri).append(']');
                        if (desc != null && !desc.isBlank()) sb.append(' ').append(desc);
                        out.add(Content.text(sb.toString()));
                    }
                }
                default -> {
                    // Unsupported block types (e.g. audio when not advertised) are ignored gracefully.
                }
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
                String url = str(m.get("url"));
                Map<String, String> headers = decodeNameValuePairs(m.get("headers"));
                out.add(new AcpClient.McpServerSpec(type, name, null, List.of(), Map.of(), url, headers));
            } else {
                String command = str(m.get("command"));
                List<String> args = decodeStringList(m.get("args"));
                Map<String, String> env = decodeNameValuePairs(m.get("env"));
                out.add(new AcpClient.McpServerSpec("stdio", name, command, args, env, null, Map.of()));
            }
        }
        return List.copyOf(out);
    }

    static AcpClient.Capabilities decodeClientCapabilities(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return AcpClient.Capabilities.EMPTY;
        boolean readTextFile = false;
        boolean writeTextFile = false;
        if (raw.get("fs") instanceof Map<?, ?> fs) {
            readTextFile = Boolean.TRUE.equals(fs.get("readTextFile"));
            writeTextFile = Boolean.TRUE.equals(fs.get("writeTextFile"));
        }
        boolean terminal = Boolean.TRUE.equals(raw.get("terminal"));
        return new AcpClient.Capabilities(readTextFile, writeTextFile, terminal);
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
        if (event instanceof AgentEvent.ToolExecutionStart start) {
            return toolCallStartUpdate(start.toolCall(), agent);
        }
        if (event instanceof AgentEvent.ToolExecutionProgress progress) {
            return toolCallUpdate(progress.toolCall().id(), "in_progress", progress.update());
        }
        if (event instanceof AgentEvent.ToolExecutionEnd end) {
            String status = end.result().isError() ? "failed" : "completed";
            return toolCallUpdate(end.toolCall(), status, end.result(), agent);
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
                case Message.ToolResult tr -> {
                    ToolResult wrapped = new ToolResult(tr.content(), tr.isError(), false, null, null);
                    sendUpdate.accept(toolCallUpdate(tr.toolCallId(), tr.isError() ? "failed" : "completed", wrapped));
                }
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
                ModelInfo info = current.info();
                choices.addFirst(selectOption(currentKey, info.id(), info.provider()));
            }
            Map<String, Object> modelOpt = new LinkedHashMap<>();
            modelOpt.put("id", CONFIG_MODEL);
            modelOpt.put("name", "Model");
            modelOpt.put("category", "model");
            modelOpt.put("type", "select");
            modelOpt.put("currentValue", currentKey);
            modelOpt.put("options", choices);
            options.add(modelOpt);
        }
        if (exposeThinkingLevels) {
            List<Map<String, Object>> levels = new ArrayList<>();
            for (ThinkingLevel level : ThinkingLevel.values()) {
                levels.add(selectOption(level.json(), capitalize(level.json()), null));
            }
            Map<String, Object> thoughtOpt = new LinkedHashMap<>();
            thoughtOpt.put("id", CONFIG_THOUGHT_LEVEL);
            thoughtOpt.put("name", "Thinking Level");
            thoughtOpt.put("category", "thought_level");
            thoughtOpt.put("type", "select");
            ThinkingLevel currentThinking =
                    session.thinkingLevel() != null ? session.thinkingLevel() : ThinkingLevel.OFF;
            thoughtOpt.put("currentValue", currentThinking.json());
            thoughtOpt.put("options", levels);
            options.add(thoughtOpt);
        }
        return options;
    }

    static Map<String, Object> configOptionUpdate(List<Map<String, Object>> configOptions) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "config_option_update");
        update.put("configOptions", configOptions);
        return update;
    }

    static Map<String, Object> usageUpdate(long used, long size) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "usage_update");
        update.put("used", used);
        update.put("size", size);
        return update;
    }

    static Map<String, Object> availableCommandsUpdate(List<AcpServer.SlashCommand> commands) {
        List<Map<String, Object>> encoded = new ArrayList<>(commands.size());
        for (AcpServer.SlashCommand cmd : commands) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", cmd.name());
            item.put("description", cmd.description());
            if (cmd.inputHint() != null && !cmd.inputHint().isBlank()) {
                item.put("input", Map.of("hint", cmd.inputHint()));
            }
            encoded.add(item);
        }
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "available_commands_update");
        update.put("availableCommands", encoded);
        return update;
    }

    static Map<String, Object> planUpdate(List<AcpClient.PlanEntry> entries) {
        List<Map<String, Object>> encoded = new ArrayList<>(entries.size());
        for (AcpClient.PlanEntry entry : entries) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("content", entry.content());
            item.put("priority", entry.priority().wire());
            item.put("status", entry.status().wire());
            encoded.add(item);
        }
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "plan");
        update.put("entries", encoded);
        return update;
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
            case ERROR -> "refusal";
        };
    }

    static String inferToolKind(String toolName, AgentTool.Annotations annotations) {
        String n = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        if (n.contains("bash") || n.contains("exec") || n.contains("shell") || n.contains("run") || n.contains("cmd")) {
            return "execute";
        }
        if (n.contains("delete") || n.contains("remove") || n.contains("rm")) return "delete";
        if (n.contains("move") || n.contains("rename")) return "move";
        if (n.contains("grep") || n.contains("find") || n.contains("search") || n.contains("glob") || n.equals("ls")) {
            return "search";
        }
        if (n.contains("fetch") || n.contains("http") || n.contains("web") || n.contains("curl")) return "fetch";
        if (n.contains("edit") || n.contains("write") || n.contains("patch") || n.contains("create")) return "edit";
        if (n.contains("read") || n.contains("view") || n.contains("cat") || n.contains("get")) return "read";
        if (annotations != null) {
            if (annotations.readOnly()) return "read";
            if (annotations.destructive()) return "edit";
            if (annotations.openWorld()) return "fetch";
        }
        return "other";
    }

    static String formatToolTitle(String toolName, Map<String, Object> args) {
        if (args != null && !args.isEmpty()) {
            for (String key : List.of("path", "file", "command", "pattern", "query", "url")) {
                Object val = args.get(key);
                if (val instanceof String s && !s.isBlank()) {
                    String compact = s.length() > 80 ? s.substring(0, 77) + "..." : s;
                    return toolName + " " + compact;
                }
            }
        }
        return toolName;
    }

    private static Map<String, Object> toolCallStartUpdate(Content.ToolCall tc, Agent agent) {
        AgentTool.Annotations annotations = findAnnotations(agent, tc.name());
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call");
        update.put("toolCallId", tc.id());
        update.put("title", formatToolTitle(tc.name(), tc.arguments()));
        update.put("name", tc.name());
        update.put("kind", inferToolKind(tc.name(), annotations));
        update.put("status", "in_progress");
        if (!tc.arguments().isEmpty()) {
            update.put("rawInput", tc.arguments());
            List<Map<String, Object>> locations = extractLocations(tc.arguments());
            if (!locations.isEmpty()) update.put("locations", locations);
        }
        return update;
    }

    private static Map<String, Object> toolCallUpdate(String toolCallId, String status, ToolResult result) {
        return toolCallUpdate(toolCallId, status, result, null);
    }

    private static Map<String, Object> toolCallUpdate(
            Content.ToolCall tc, String status, ToolResult result, Agent agent) {
        Map<String, Object> diff = (result != null && !result.isError()) ? extractDiff(tc, result, agent) : null;
        return toolCallUpdate(tc.id(), status, result, diff);
    }

    private static Map<String, Object> toolCallUpdate(
            String toolCallId, String status, ToolResult result, Map<String, Object> diffBlock) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call_update");
        update.put("toolCallId", toolCallId);
        update.put("status", status);
        if (result != null) {
            List<Map<String, Object>> content = new ArrayList<>();
            if (diffBlock != null) content.add(diffBlock);
            content.addAll(encodeToolCallContent(result.content()));
            if (!content.isEmpty()) update.put("content", content);
            Object rawOutput = result.details() != null ? result.details() : result.text();
            if (rawOutput != null) update.put("rawOutput", rawOutput);
        }
        return update;
    }

    private static Map<String, Object> extractDiff(Content.ToolCall tc, ToolResult result, Agent agent) {
        Map<String, Object> args = tc.arguments();
        String path = str(args.get("path"));
        if (path == null || path.isBlank()) return null;
        String oldText = firstString(args, "oldText", "old_text");
        String newText = firstString(args, "newText", "new_text");
        if (newText == null && "edit".equals(inferToolKind(tc.name(), findAnnotations(agent, tc.name())))) {
            newText = str(args.get("content"));
        }
        if (newText == null) return null;
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("type", "diff");
        diff.put("path", path);
        if (oldText != null) diff.put("oldText", oldText);
        diff.put("newText", newText);
        return diff;
    }

    private static String firstString(Map<String, Object> map, String firstKey, String secondKey) {
        String v = str(map.get(firstKey));
        return v != null ? v : str(map.get(secondKey));
    }

    private static List<Map<String, Object>> encodeToolCallContent(List<Content> blocks) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Content block : blocks) {
            Map<String, Object> encoded = encodeContentBlock(block);
            if (encoded != null) {
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("type", "content");
                wrapper.put("content", encoded);
                out.add(wrapper);
            }
        }
        return out;
    }

    private static Map<String, Object> chunkUpdate(String sessionUpdate, Content block) {
        return chunkUpdate(sessionUpdate, encodeContentBlock(block));
    }

    private static Map<String, Object> chunkUpdate(String sessionUpdate, Map<String, Object> encodedContent) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", sessionUpdate);
        update.put("content", encodedContent);
        return update;
    }

    private static Map<String, Object> encodeContentBlock(Content block) {
        if (block instanceof Content.Text t) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "text");
            m.put("text", t.text());
            return m;
        }
        if (block instanceof Content.Image img) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "image");
            m.put("data", img.data());
            m.put("mimeType", img.mimeType());
            return m;
        }
        return null;
    }

    private static List<Map<String, Object>> extractLocations(Map<String, Object> args) {
        Object pathObj = args.get("path");
        if (!(pathObj instanceof String path) || path.isBlank()) return List.of();
        Map<String, Object> loc = new LinkedHashMap<>();
        loc.put("path", path);
        Object lineObj = args.get("line");
        if (!(lineObj instanceof Number)) lineObj = args.get("offset");
        if (lineObj instanceof Number n && n.intValue() >= 0) loc.put("line", n.intValue());
        return List.of(loc);
    }

    private static AgentTool.Annotations findAnnotations(Agent agent, String toolName) {
        if (agent == null || toolName == null) return AgentTool.Annotations.DEFAULT;
        for (AgentTool<?> tool : agent.tools()) {
            if (tool.name().equals(toolName)) return tool.metadata().annotations();
        }
        return AgentTool.Annotations.DEFAULT;
    }

    private static Map<String, Object> selectOption(String value, String name, String description) {
        Map<String, Object> opt = new LinkedHashMap<>();
        opt.put("value", value);
        opt.put("name", name);
        if (description != null && !description.isBlank()) opt.put("description", description);
        return opt;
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
        for (Object item : list) {
            if (item != null) out.add(String.valueOf(item));
        }
        return List.copyOf(out);
    }

    static String str(Object v) {
        return v instanceof String s ? s : null;
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
