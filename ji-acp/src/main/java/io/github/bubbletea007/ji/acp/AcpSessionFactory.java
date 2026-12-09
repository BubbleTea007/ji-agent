package io.github.bubbletea007.ji.acp;

import java.util.List;
import java.util.Objects;

import io.github.bubbletea007.ji.core.AgentSession;

/**
 * SPI for creating or loading an {@link AgentSession} in response to ACP {@code session/new} and
 * {@code session/load} requests.
 */
@FunctionalInterface
public interface AcpSessionFactory {

    /**
     * Immutable request context supplied when opening an ACP session.
     *
     * @param sessionId {@code null} on {@code session/new}, or the requested session ID on {@code session/load}
     * @param cwd working directory requested by the ACP client
     * @param additionalDirectories additional workspace directories supplied by the client
     * @param mcpServers MCP server configurations forwarded by the client
     * @param client outbound handle to the connected ACP client (capabilities, permissions, fs)
     */
    record Context(
            String sessionId,
            String cwd,
            List<String> additionalDirectories,
            List<AcpClient.McpServerSpec> mcpServers,
            AcpClient client) {
        public Context {
            cwd = cwd == null ? "" : cwd;
            additionalDirectories = additionalDirectories == null ? List.of() : List.copyOf(additionalDirectories);
            mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
            Objects.requireNonNull(client, "client");
        }

        public boolean isLoad() {
            return sessionId != null && !sessionId.isBlank();
        }
    }

    /**
     * Creates a new session (when {@code context.sessionId() == null}) or loads an existing one.
     * Return {@code null} on {@code session/load} to signal ACP {@code -32002 Resource not found}.
     */
    AgentSession open(Context context);
}
