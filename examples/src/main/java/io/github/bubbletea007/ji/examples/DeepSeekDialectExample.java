package io.github.bubbletea007.ji.examples;

import java.nio.file.Path;

import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Demonstrates connecting an OpenAI-compatible vendor (DeepSeek) via {@link Models.Dialect},
 * mounting a read-only {@link Workspace} plugin, and running a persisted {@link AgentSession}.
 */
public final class DeepSeekDialectExample {
    private DeepSeekDialectExample() {}

    public static void main(String[] args) {
        ChatModel model = Models.compatible("https://api.deepseek.com/v1", "deepseek-reasoner")
                .provider("deepseek")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .reasoning(true)
                .dialect(Models.Dialect.DEEPSEEK)
                .build();
        Agent agent = Agent.builder(model)
                .systemPrompt("You are a helpful Java engineer.")
                .thinkingLevel(ThinkingLevel.MEDIUM)
                .plugin(Workspace.readOnly(Path.of(".")))
                .build();

        try (SessionManager sessions = SessionManager.of(agent, SessionStore.inMemory());
                AgentSession session = sessions.open("demo-session")) {
            AgentResponse response = session.stream(
                            "List the files in the current directory and summarize what this repo is.")
                    .onText(System.out::print)
                    .complete();
            System.out.println("\n[tokens: " + response.usage().totalTokens() + "]");
        }
    }
}
