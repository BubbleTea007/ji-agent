package io.github.bubbletea007.ji.spring;

import io.github.bubbletea007.ji.mcp.McpPlugin;

/**
 * Callback interface for customizing the auto-configured {@link McpPlugin.Builder} (for example, to
 * add dynamic authentication headers, custom annotation mappers, or programmatic MCP servers).
 */
@FunctionalInterface
public interface McpPluginBuilderCustomizer {
    void customize(McpPlugin.Builder builder);
}
