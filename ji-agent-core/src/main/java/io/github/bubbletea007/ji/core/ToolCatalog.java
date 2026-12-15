package io.github.bubbletea007.ji.core;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.bubbletea007.ji.ai.ToolDefinition;

/**
 * Pure immutable projection of the tools visible to the model and callable from nested tools.
 * Overlay order is {@code agentTools < runScopedTools < per-turn ModelCall override}; same-name
 * tools fully shadow earlier entries including their exposure.
 */
final class ToolCatalog {
    record Catalog(Map<String, AgentTool<?>> modelTools, Map<String, AgentTool<?>> callableTools) {
        Catalog {
            modelTools = Collections.unmodifiableMap(new LinkedHashMap<>(modelTools == null ? Map.of() : modelTools));
            callableTools =
                    Collections.unmodifiableMap(new LinkedHashMap<>(callableTools == null ? Map.of() : callableTools));
        }

        List<AgentTool<?>> modelToolList() {
            return List.copyOf(modelTools.values());
        }

        List<ToolDefinition> declarations() {
            return AgentTool.declarations(modelTools.values());
        }

        Catalog withTurnTools(Collection<? extends AgentTool<?>> overriddenTools) {
            Map<String, AgentTool<?>> overridden = new LinkedHashMap<>();
            if (overriddenTools != null) {
                for (AgentTool<?> tool : overriddenTools) {
                    if (tool != null) overridden.put(tool.name(), tool);
                }
            }
            Map<String, AgentTool<?>> nextModel = new LinkedHashMap<>();
            for (Map.Entry<String, AgentTool<?>> entry : overridden.entrySet()) {
                if (entry.getValue().metadata().exposure() != AgentTool.Exposure.HIDDEN) {
                    nextModel.put(entry.getKey(), entry.getValue());
                }
            }
            Map<String, AgentTool<?>> nextCallable = new LinkedHashMap<>(callableTools);
            nextCallable.keySet().removeAll(modelTools.keySet());
            nextCallable.keySet().removeAll(overridden.keySet());
            for (Map.Entry<String, AgentTool<?>> entry : overridden.entrySet()) {
                if (entry.getValue().metadata().exposure().isNestedCallable()) {
                    nextCallable.put(entry.getKey(), entry.getValue());
                }
            }
            return new Catalog(nextModel, nextCallable);
        }
    }

    private record Entry(AgentTool<?> tool, boolean runScoped) {}

    private ToolCatalog() {}

    static Catalog resolve(
            Collection<? extends AgentTool<?>> agentTools,
            Collection<? extends AgentTool<?>> runScopedTools,
            Set<String> activeToolsFilter) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        if (agentTools != null) {
            for (AgentTool<?> tool : agentTools) {
                if (tool != null) entries.put(tool.name(), new Entry(tool, false));
            }
        }
        if (runScopedTools != null) {
            for (AgentTool<?> tool : runScopedTools) {
                if (tool != null) entries.put(tool.name(), new Entry(tool, true));
            }
        }
        Map<String, AgentTool<?>> model = new LinkedHashMap<>();
        Map<String, AgentTool<?>> callable = new LinkedHashMap<>();
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            String name = item.getKey();
            AgentTool<?> tool = item.getValue().tool();
            AgentTool.Exposure exposure = tool.metadata().exposure();
            boolean modelVisible = item.getValue().runScoped()
                    ? exposure.isModelVisible()
                    : (activeToolsFilter != null
                            ? activeToolsFilter.contains(name) && exposure != AgentTool.Exposure.HIDDEN
                            : exposure.isModelVisible());
            if (modelVisible) model.put(name, tool);
            if (exposure.isNestedCallable()) callable.put(name, tool);
        }
        return new Catalog(model, callable);
    }
}
