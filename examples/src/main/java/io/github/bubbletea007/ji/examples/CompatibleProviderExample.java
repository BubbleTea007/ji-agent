package io.github.bubbletea007.ji.examples;

import java.nio.file.Path;
import java.util.Map;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.jsonl.JsonlSessionStore;
import io.github.bubbletea007.ji.workspace.Workspace;

/**
 * Demonstrates connecting an OpenAI-compatible provider (DeepSeek) via {@link Models#compatible}
 * and {@code extraBody}, mounting a read-only {@link Workspace} plugin, and running a JSONL-persisted
 * {@link AgentSession}.
 */
public final class CompatibleProviderExample {
    private CompatibleProviderExample() {}

    public static void main(String[] args) {
        String modelId = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-v4-pro");
        ChatModel model = Models.compatible("deepseek", "https://api.deepseek.com/v1", modelId)
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .reasoning(true)
                .extraBody("thinking", Map.of("type", "enabled"))
                .build();
        Workspace workspace = Workspace.readOnly(Path.of("."));
        Agent agent = Agent.builder(model)
                .systemPrompt("You are a helpful Java engineer.")
                .plugin(workspace)
                .build();

        JsonlSessionStore store = new JsonlSessionStore(workspace.path().resolve(".ji/sessions"));
        try (SessionManager sessions = SessionManager.builder(agent, store)
                        .cwd(workspace.path().toString())
                        .build();
                AgentSession session = sessions.open("demo-session")) {
            AgentResponse response = session.stream(
                            "List the files in the current directory and summarize what this repo is.")
                    .onText(System.out::print)
                    .complete();
            System.out.println("\n[tokens: " + response.usage().totalTokens() + "]");
        }
    }
}
