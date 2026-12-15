package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;

import static org.assertj.core.api.Assertions.assertThat;

class ToolCatalogTest {

    @Test
    void sameNameRunScopedHiddenFullyShadowsAgentTool() {
        AgentTool<?> agentTool = tool("x", AgentTool.Exposure.DIRECT);
        AgentTool<?> hidden = tool("x", AgentTool.Exposure.HIDDEN);

        ToolCatalog.Catalog catalog = ToolCatalog.resolve(List.of(agentTool), List.of(hidden), null);

        assertThat(catalog.modelTools()).isEmpty();
        assertThat(catalog.callableTools()).isEmpty();
    }

    @Test
    void activeFilterActivatesDeferredAgentToolButNeverMakesRunScopedDeferredVisible() {
        AgentTool<?> direct = tool("direct", AgentTool.Exposure.DIRECT);
        AgentTool<?> deferred = tool("deferred", AgentTool.Exposure.DEFERRED);
        AgentTool<?> extraDeferred = tool("extra", AgentTool.Exposure.DEFERRED);

        ToolCatalog.Catalog filtered =
                ToolCatalog.resolve(List.of(direct, deferred), List.of(extraDeferred), Set.of("deferred"));
        assertThat(filtered.modelTools()).containsOnlyKeys("deferred");
        assertThat(filtered.callableTools()).containsOnlyKeys("direct", "deferred", "extra");

        ToolCatalog.Catalog unfiltered = ToolCatalog.resolve(List.of(direct, deferred), List.of(extraDeferred), null);
        assertThat(unfiltered.modelTools()).containsOnlyKeys("direct");
        assertThat(unfiltered.callableTools()).containsOnlyKeys("direct", "deferred", "extra");

        ToolCatalog.Catalog onlyExtra =
                ToolCatalog.resolve(List.of(direct, deferred), List.of(extraDeferred), Set.of("extra"));
        assertThat(onlyExtra.modelTools()).isEmpty();
        assertThat(onlyExtra.callableTools()).containsOnlyKeys("direct", "deferred", "extra");
    }

    @Test
    void turnToolsExplicitlyActivateDeferredAndHiddenFullyShadows() {
        AgentTool<?> direct = tool("a", AgentTool.Exposure.DIRECT);
        AgentTool<?> deferred = tool("d", AgentTool.Exposure.DEFERRED);
        ToolCatalog.Catalog base = ToolCatalog.resolve(List.of(direct, deferred), List.of(), null);

        ToolCatalog.Catalog explicitDeferred = base.withTurnTools(List.of(deferred));
        assertThat(explicitDeferred.modelTools()).containsOnlyKeys("d");
        assertThat(explicitDeferred.callableTools()).containsOnlyKeys("d");
        assertThat(explicitDeferred.declarations()).extracting(d -> d.name()).containsExactly("d");

        ToolCatalog.Catalog hiddenShadow = base.withTurnTools(List.of(tool("d", AgentTool.Exposure.HIDDEN)));
        assertThat(hiddenShadow.modelTools()).isEmpty();
        assertThat(hiddenShadow.callableTools()).isEmpty();
    }

    @Test
    void declarationsOnlyDefensivelyFiltersHidden() {
        AgentTool<?> deferred = tool("d", AgentTool.Exposure.DEFERRED);
        AgentTool<?> hidden = tool("h", AgentTool.Exposure.HIDDEN);
        assertThat(AgentTool.declarations(List.of(deferred, hidden)))
                .extracting(d -> d.name())
                .containsExactly("d");
    }

    @Test
    void sessionActiveToolsCanActivateDeferredToolEndToEnd() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "deferred_tool", Map.of())
                .enqueueText("done");
        AgentTool<?> deferredTool = tool("deferred_tool", AgentTool.Exposure.DEFERRED);
        Agent agent = Agent.builder(model).tool(deferredTool).build();

        try (AgentSession session = agent.newSession("deferred-active")) {
            session.setActiveTools(Set.of("deferred_tool"));
            assertThat(session.run("go").text()).isEqualTo("done");
            assertThat(model.requests().getFirst().prompt().tools())
                    .extracting(t -> t.name())
                    .contains("deferred_tool");
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .singleElement()
                    .isInstanceOfSatisfying(
                            Message.ToolResult.class,
                            tr -> assertThat(tr.text()).isEqualTo("deferred_tool"));
        }
    }

    @Test
    void modelCallOverrideCanExplicitlyDeclareAndExecuteDeferredTool() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "override_deferred", Map.of())
                .enqueueText("done");
        AgentTool<?> overrideTool = tool("override_deferred", AgentTool.Exposure.DEFERRED);
        Agent agent = Agent.builder(model)
                .interceptor(AgentInterceptor.beforeModel(call -> call.withTool(overrideTool)))
                .build();

        try (AgentSession session = agent.newSession("override-deferred")) {
            assertThat(session.run("go").text()).isEqualTo("done");
            assertThat(model.requests().getFirst().prompt().tools())
                    .extracting(t -> t.name())
                    .contains("override_deferred");
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .singleElement()
                    .isInstanceOfSatisfying(
                            Message.ToolResult.class,
                            tr -> assertThat(tr.text()).isEqualTo("override_deferred"));
        }
    }

    private static AgentTool<?> tool(String name, AgentTool.Exposure exposure) {
        return AgentTool.ofMap(name, "Tool " + name, Schema.emptyObject(), (args, ctx) -> ToolResult.text(name))
                .withExposure(exposure);
    }
}
