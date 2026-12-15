package io.github.bubbletea007.ji.spring;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import io.github.bubbletea007.ji.mcp.McpConnection;
import io.github.bubbletea007.ji.mcp.McpPlugin;

/** Auto-configures a declarative {@link McpPlugin} from {@code ji.mcp.servers.*}. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = {"io.github.bubbletea007.ji.mcp.McpPlugin", "io.modelcontextprotocol.client.McpClient"})
@EnableConfigurationProperties(JiProperties.class)
public class JiMcpAutoConfiguration {

    @Bean(destroyMethod = "close")
    @Conditional(JiAutoConfiguration.OnMcpServersCondition.class)
    @ConditionalOnMissingBean
    McpPlugin jiMcpPlugin(JiProperties properties) {
        JiProperties.McpProps mcp = properties.mcp();
        List<McpConnection.ServerConfig> configs = new ArrayList<>(mcp.servers().size());
        mcp.servers().forEach((name, s) -> configs.add(toServerConfig(name, s)));
        McpPlugin plugin = McpPlugin.connect(configs.toArray(McpConnection.ServerConfig[]::new));
        if (mcp.prefixToolNames() != null) plugin = plugin.withPrefixToolNames(mcp.prefixToolNames());
        if (mcp.maxOutputChars() >= 0) plugin = plugin.withMaxOutputChars(mcp.maxOutputChars());
        if (mcp.trustAnnotations()) plugin = plugin.withTrustAnnotations(true);
        return plugin;
    }

    static McpConnection.ServerConfig toServerConfig(String name, JiProperties.McpServerProps s) {
        McpConnection.Protocol protocol = switch (s.protocol()) {
            case AUTO -> McpConnection.Protocol.AUTO;
            case SESSION -> McpConnection.Protocol.SESSION;
            case STATELESS -> McpConnection.Protocol.STATELESS;
        };
        JiProperties.McpTransport transport = s.transport();
        if (transport == null) {
            transport = (s.url() != null && !s.url().isBlank())
                    ? JiProperties.McpTransport.HTTP
                    : JiProperties.McpTransport.STDIO;
        }
        if (transport == JiProperties.McpTransport.HTTP) {
            if (s.url() == null || s.url().isBlank()) {
                throw new JiConfigurationException(
                        "MCP server '" + name + "' uses HTTP transport but 'ji.mcp.servers." + name
                                + ".url' is missing.",
                        "Set 'ji.mcp.servers." + name
                                + ".url' to the MCP server endpoint URL, or set transport=STDIO with a command.");
            }
            return new McpConnection.ServerConfig.Http(name, s.url(), s.headers(), null, s.timeout(), protocol);
        }
        if (s.command() == null || s.command().isBlank()) {
            throw new JiConfigurationException(
                    "MCP server '" + name + "' uses STDIO transport but 'ji.mcp.servers." + name
                            + ".command' is missing.",
                    "Set 'ji.mcp.servers." + name
                            + ".command' to the executable path, or set 'ji.mcp.servers." + name
                            + ".url' for HTTP transport.");
        }
        return new McpConnection.ServerConfig.Stdio(name, s.command(), s.args(), s.env(), s.timeout(), protocol);
    }
}
