/**
 * Standalone Model Context Protocol (MCP) client bridge supporting both {@code Stdio} and
 * {@code Streamable HTTP} transports across stateful {@code SESSION} and stateless protocols.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.mcp.McpPlugin} — Connects configured MCP servers and mounts
 *       discovered tools onto an {@code Agent.Builder} with conservative {@code UNTRUSTED}
 *       annotations by default.</li>
 *   <li>{@link io.github.bubbletea007.ji.mcp.McpConnection} — Transport-agnostic MCP connection
 *       abstraction and server configuration records.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.mcp;
