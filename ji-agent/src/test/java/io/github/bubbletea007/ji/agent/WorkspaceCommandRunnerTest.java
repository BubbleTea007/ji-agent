package io.github.bubbletea007.ji.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceCommandRunnerTest {

    @TempDir
    Path workspace;

    @Test
    void workspaceInheritsRunnerAndPolicyThroughResolveAndBash() throws Exception {
        RecordingRunner runner = new RecordingRunner();
        SandboxPolicy policy = SandboxPolicy.host(workspace).withNetwork(SandboxPolicy.NetworkAccess.DENY);
        Workspace workspaceBundle =
                Workspace.allTools(workspace).withCommandRunner(runner).withSandboxPolicy(policy);

        assertThat(workspaceBundle.commandRunner()).isSameAs(runner);
        assertThat(workspaceBundle.sandboxPolicy()).isSameAs(policy);
        Workspace child = workspaceBundle.resolve("child");
        assertThat(child.commandRunner()).isSameAs(runner);
        assertThat(child.sandboxPolicy()).isSameAs(policy);

        Agent.Builder builder = Agent.builder(stubModel());
        workspaceBundle.configure(builder);
        Agent agent = builder.build();
        AgentTool<?> bash = agent.tools().stream()
                .filter(tool -> "bash".equals(tool.name()))
                .findFirst()
                .orElseThrow();
        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> typed = (AgentTool<Map<String, Object>>) bash;
        AgentTool.Context context = AgentTool.Context.builder("c1", "bash")
                .sessionId("s1")
                .runContext(new RunContext())
                .build();

        ToolResult result = typed.execute(Map.of("command", "echo hi"), context);

        assertThat(result.isError()).isFalse();
        assertThat(result.text()).isEqualTo("ok");
        assertThat(runner.lastCommand.commandLine()).isEqualTo("echo hi");
        assertThat(runner.lastPolicy.requiresNetworkIsolation()).isTrue();
    }

    @Test
    void workspaceEnvironmentSettingsComeOnlyFromSandboxPolicy() {
        SandboxPolicy policy = SandboxPolicy.host(workspace).withEnvironment(true, List.of("CUSTOM_SECRET"));
        Workspace bundle = Workspace.allTools(workspace).withSandboxPolicy(policy);

        assertThat(bundle.inheritFullBashEnv()).isTrue();
        assertThat(bundle.bashEnvAllowlist()).contains("CUSTOM_SECRET");
        assertThat(bundle.sandboxPolicy().inheritEnvironment()).isTrue();
        assertThat(bundle.sandboxPolicy().environmentAllowlist()).contains("CUSTOM_SECRET");
        assertThat(bundle.resolve("child").inheritFullBashEnv()).isTrue();
        assertThat(bundle.resolve("child").bashEnvAllowlist()).contains("CUSTOM_SECRET");
    }

    private static ChatModel stubModel() {
        ModelInfo info = ModelInfo.of("test", "m");
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    ChatModel.Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                return new Message.Assistant(
                        List.of(Content.text("ok")), "test", "m", Usage.ZERO, StopReason.STOP, null);
            }
        };
    }

    private static final class RecordingRunner implements CommandRunner {
        private final Capabilities capabilities = new Capabilities(true, true, true, true);
        private Command lastCommand;
        private SandboxPolicy lastPolicy;

        @Override
        public Capabilities capabilities() {
            return capabilities;
        }

        @Override
        public Result run(
                Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress) {
            lastCommand = command;
            lastPolicy = policy;
            if (progress != null) progress.accept("ok");
            return new Result(0, "ok", false);
        }
    }
}
