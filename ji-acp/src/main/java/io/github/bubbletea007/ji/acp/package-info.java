/**
 * Zero-extra-dependency Agent Client Protocol (ACP v1) NDJSON JSON-RPC 2.0 server exposing any
 * {@code ji-agent} {@code Agent} or {@code SessionManager} to JetBrains IDEs and Zed.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.acp.AcpServer} — Configures and serves ACP v1 over stdio
 *       or custom streams, bridging thoughts, diffs, slash commands, model selection, and IDE
 *       permission dialogs.</li>
 *   <li>{@link io.github.bubbletea007.ji.acp.AcpClient} and
 *       {@link io.github.bubbletea007.ji.acp.AcpSessionFactory} — Client callbacks (plans, IDE
 *       buffer R/W, permission requests) and per-workspace session resolution.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.acp;
