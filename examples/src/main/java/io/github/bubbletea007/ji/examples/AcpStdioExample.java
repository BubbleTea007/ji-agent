package io.github.bubbletea007.ji.examples;

import java.io.IOException;
import java.nio.file.Path;

import io.github.bubbletea007.ji.acp.AcpServer;
import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Runnable ACP v1 stdio server exposing a workspace-equipped {@code ji-agent} to ACP-compatible
 * IDEs (JetBrains IntelliJ IDEA / Zed).
 *
 * <p>Example IDE {@code acp.json} entry:
 *
 * <pre>{@code
 * {
 *   "agent_servers": {
 *     "ji-agent": {
 *       "command": "java",
 *       "args": ["-cp", "<classpath>", "io.github.bubbletea007.ji.examples.AcpStdioExample"],
 *       "env": { "OPENAI_API_KEY": "..." }
 *     }
 *   }
 * }
 * }</pre>
 */
public final class AcpStdioExample {
    private AcpStdioExample() {}

    public static void main(String[] args) throws IOException {
        Path root = Path.of(args.length > 0 ? args[0] : System.getProperty("user.dir"));
        ChatModel model = Models.openai(System.getenv().getOrDefault("JI_MODEL", "gpt-6.2-sol"))
                .build()
                .withRetry(2);
        ModelRegistry registry = ModelRegistry.of(model);
        Workspace workspace = Workspace.of(root);

        Agent agent = Agent.builder(model)
                .systemPrompt("You are Ji, a concise Java 21 coding assistant.")
                .plugin(workspace)
                .build();

        try (SessionManager sessions =
                workspace.sessions(agent).modelRegistry(registry).build()) {
            AcpServer.builder(sessions)
                    .name("ji-agent")
                    .title("Ji Coding Agent")
                    .modelRegistry(registry)
                    .approval(handler ->
                            Approval.builder(handler).forDestructive().build())
                    .serveStdio();
        }
    }
}
