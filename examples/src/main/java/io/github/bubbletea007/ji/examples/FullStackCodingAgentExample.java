package io.github.bubbletea007.ji.examples;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

import io.github.bubbletea007.ji.acp.AcpServer;
import io.github.bubbletea007.ji.agent.SkillSources;
import io.github.bubbletea007.ji.agent.StandardTools;
import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.codemode.CodeMode;
import io.github.bubbletea007.ji.codemode.CodeSandbox;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.middleware.Compactor;
import io.github.bubbletea007.ji.middleware.Interceptors;
import io.github.bubbletea007.ji.middleware.Skills;
import io.github.bubbletea007.ji.middleware.Subagents;

/**
 * Full-stack frontier Java 21 Coding Agent showcasing {@link Workspace}, {@link Skills}
 * ({@code .agents/skills}), {@link CodeMode} (sandboxed ES2024 {@code Promise.all} tool
 * orchestration), async Virtual-Thread {@link Subagents}, {@link Compactor}, and {@link AcpServer}
 * (JetBrains IDEs &amp; Zed).
 *
 * <p>Run as an ACP v1 IDE server (default):
 * <pre>{@code
 * OPENAI_API_KEY=... java -cp <classpath> io.github.bubbletea007.ji.examples.FullStackCodingAgentExample /path/to/repo
 * }</pre>
 *
 * <p>Or run a single streaming CLI prompt:
 * <pre>{@code
 * OPENAI_API_KEY=... java -cp <classpath> io.github.bubbletea007.ji.examples.FullStackCodingAgentExample --prompt "Summarize this repo's architecture"
 * }</pre>
 */
public final class FullStackCodingAgentExample {
    private FullStackCodingAgentExample() {}

    public static void main(String[] args) throws IOException {
        Path workspaceRoot = Path.of(System.getProperty("user.dir"));
        String cliPrompt = null;
        for (int i = 0; i < args.length; i++) {
            if ("--prompt".equals(args[i]) && i + 1 < args.length) {
                cliPrompt = args[++i];
            } else if (!args[i].startsWith("--")) {
                workspaceRoot = Path.of(args[i]);
            }
        }

        ChatModel model = Models.openai(System.getenv().getOrDefault("JI_MODEL", "gpt-4.1-mini"))
                .build()
                .withRetry(2);
        ModelRegistry registry = ModelRegistry.of(model);

        if (cliPrompt != null) {
            try (CodeSandbox sandbox = CodeSandbox.create()) {
                Agent agent = buildCoordinator(model, workspaceRoot, sandbox);
                AgentResponse response =
                        agent.stream(cliPrompt).onText(System.out::print).complete();
                System.out.printf(
                        "%n[turns=%d, tokens=%d, cacheHit=%.0f%%, duration=%dms]%n",
                        response.turns(),
                        response.usage().totalTokens(),
                        response.cacheHitRate() * 100.0,
                        response.duration().toMillis());
            }
            return;
        }

        Path fallbackRoot = workspaceRoot;
        try (CodeSandbox sharedSandbox = CodeSandbox.create()) {
            AcpServer.builder(ctx -> {
                        Path root = ctx.cwd().isBlank() ? fallbackRoot : Path.of(ctx.cwd());
                        Agent agent = buildCoordinator(model, root, sharedSandbox);
                        return ctx.isLoad() ? null : agent.newSession();
                    })
                    .name("ji-coding-agent")
                    .title("Ji Full-Stack Coding Agent")
                    .modelRegistry(registry)
                    .approval(handler ->
                            Approval.builder(handler).forDestructive().build())
                    .serveStdio();
        }
    }

    static Agent buildCoordinator(ChatModel model, Path workspaceRoot, CodeSandbox sharedSandbox) {
        Workspace subagentWorkspace = Workspace.of(workspaceRoot).readOnly().withLoadSkills(false);
        Workspace coordinatorWorkspace = subagentWorkspace.withTools(Workspace.ToolsMode.NONE);
        Skills skills = Skills.builder()
                .source(SkillSources.workspace(workspaceRoot))
                .enableSlashCommands()
                .build();

        Agent researcher = Agent.builder(model)
                .systemPrompt("You are a fast, read-only codebase researcher. Cite exact files and line numbers.")
                .plugin(subagentWorkspace)
                .maxTurns(12)
                .build();

        Agent reviewer = Agent.builder(model)
                .systemPrompt("You are a rigorous Java 21 reviewer focused on concurrency, safety, and edge cases.")
                .plugin(subagentWorkspace)
                .maxTurns(12)
                .build();

        Subagents subagents = Subagents.builder()
                .agent("researcher", "Parallel codebase exploration and architecture tracing", researcher)
                .agent("reviewer", "Deep Java 21 safety, concurrency, and API review", reviewer)
                .maxConcurrent(4)
                .defaultSubagentTimeout(Duration.ofMinutes(2))
                .build();

        CodeMode codeMode = CodeMode.builder()
                .tools(StandardTools.readOnly(workspaceRoot, true))
                .sandbox(sharedSandbox)
                .build();

        return Agent.builder(model)
                .systemPrompt(
                        "You are Ji, a concise Java 21 engineering agent. Prefer `codemode` for multi-file filtering "
                                + "and `spawn_agent` for independent parallel investigations.")
                .plugin(coordinatorWorkspace)
                .plugin(skills)
                .plugin(codeMode)
                .plugin(subagents)
                .interceptor(Compactor.of(model))
                .interceptor(Interceptors.loopGuard(3))
                .interceptor(Interceptors.softLanding(25))
                .build();
    }
}
