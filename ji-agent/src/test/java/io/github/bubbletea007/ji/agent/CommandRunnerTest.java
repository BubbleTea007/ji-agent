package io.github.bubbletea007.ji.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;

class CommandRunnerTest {

    @TempDir
    Path workspace;

    @Test
    void customRunnerReceivesCommandPolicyAndProgress() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false), new CommandRunner.Result(0, "ok", false));
        StandardTools.WriteToolset writer = writer(runner, SandboxPolicy.host(workspace));

        StringBuilder progress = new StringBuilder();
        ToolResult result = writer.bash("echo hi", Optional.of(5), context(progress::append));

        assertThat(result.isError()).isFalse();
        assertThat(result.text()).isEqualTo("ok");
        assertThat(progress).hasToString("streamed");
        assertThat(runner.lastCommand.commandLine()).isEqualTo("echo hi");
        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofSeconds(5));
        assertThat(runner.lastPolicy.workingDirectory())
                .isEqualTo(workspace.toAbsolutePath().normalize());
    }

    @Test
    void policyRequiringNetworkIsolationFailsClosedWhenRunnerCannotEnforceIt() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false), new CommandRunner.Result(0, "ran", false));
        StandardTools.WriteToolset writer =
                writer(runner, SandboxPolicy.host(workspace).withNetwork(SandboxPolicy.NetworkAccess.DENY));

        ToolResult result = writer.bash("curl https://example.com", Optional.empty(), context(null));

        assertThat(result.isError()).isTrue();
        assertThat(result.text()).contains("cannot enforce network");
        assertThat(runner.lastCommand).isNull();
    }

    @Test
    void capableRunnerAcceptsFilesystemAndNetworkIsolation() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(true, true, true, true), new CommandRunner.Result(0, "isolated", false));
        SandboxPolicy policy = SandboxPolicy.host(workspace)
                .withNetwork(SandboxPolicy.NetworkAccess.DENY)
                .withWritableRoots(List.of(workspace))
                .withReadOnlyRoots(List.of(Path.of("/usr")));
        StandardTools.WriteToolset writer = writer(runner, policy);

        ToolResult result = writer.bash("echo isolated", Optional.empty(), context(null));

        assertThat(result.isError()).isFalse();
        assertThat(result.text()).isEqualTo("isolated");
        assertThat(runner.lastPolicy.requiresFilesystemIsolation()).isTrue();
        assertThat(runner.lastPolicy.requiresNetworkIsolation()).isTrue();
    }

    @Test
    void timeoutFromRunnerMapsToToolError() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false),
                new CommandRunner.Result(-1, "partial", true));
        StandardTools.WriteToolset writer = writer(runner, SandboxPolicy.host(workspace));

        ToolResult result = writer.bash("sleep 10", Optional.of(1), context(null));

        assertThat(result.isError()).isTrue();
        assertThat(result.text()).contains("timed out after 1s").contains("partial");
    }

    private StandardTools.WriteToolset writer(CommandRunner runner, SandboxPolicy policy) {
        return new StandardTools.WriteToolset(workspace, true, false, Set.of(), policy, runner);
    }

    private static AgentTool.Context context(Consumer<String> progress) {
        AgentTool.Context.Builder builder =
                AgentTool.Context.builder("call-1", "bash").sessionId("s1").runContext(new RunContext());
        if (progress != null) builder.progressSink(update -> progress.accept(update.text()));
        return builder.build();
    }

    private static final class RecordingRunner implements CommandRunner {
        private final Capabilities capabilities;
        private final Result result;
        private Command lastCommand;
        private SandboxPolicy lastPolicy;

        private RecordingRunner(Capabilities capabilities, Result result) {
            this.capabilities = capabilities;
            this.result = result;
        }

        @Override
        public Capabilities capabilities() {
            return capabilities;
        }

        @Override
        public Result run(
                Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress) {
            lastCommand = command;
            lastPolicy = policy;
            if (progress != null) progress.accept("streamed");
            return result;
        }
    }
}
