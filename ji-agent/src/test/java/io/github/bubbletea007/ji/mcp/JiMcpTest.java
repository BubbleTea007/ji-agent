package io.github.bubbletea007.ji.mcp;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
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

        McpPlugin plugin = McpPlugin.of(true, fakeConn).withMaxOutputChars(100);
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
                Map.of(), new AgentTool.Context("s1", "c2", null, "ops__dump", CancellationToken.none(), null, null));
        assertThat(res.text())
                .startsWith("A".repeat(50))
                .contains("[truncated 706 chars]")
                .contains("remaining output truncated")
                .doesNotContain("B".repeat(50));
        assertThat(res.detailsAs(LogStats.class)).contains(new LogStats(806, "ok"));
    }
}
