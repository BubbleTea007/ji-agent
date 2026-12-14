package io.github.bubbletea007.ji.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThatThrownBy(() ->
                        writer(runner, SandboxPolicy.host(workspace).withNetwork(SandboxPolicy.NetworkAccess.DENY)))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("cannot enforce network");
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

    @Test
    void bashTimeoutIsCappedByTheSandboxPolicy() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false), new CommandRunner.Result(0, "ok", false));
        StandardTools.WriteToolset writer =
                writer(runner, SandboxPolicy.host(workspace).withMaxDuration(Duration.ofSeconds(10)));

        writer.bash("echo hi", Optional.of(300), context(null));
        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofSeconds(10));

        writer.bash("echo hi", Optional.empty(), context(null));
        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofSeconds(10));

        writer.bash("echo hi", Optional.of(3), context(null));
        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void bashTimeoutDefaultsToPolicyAboveLegacySixtySeconds() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false), new CommandRunner.Result(0, "ok", false));
        StandardTools.WriteToolset writer =
                writer(runner, SandboxPolicy.host(workspace).withMaxDuration(Duration.ofSeconds(120)));

        writer.bash("echo hi", Optional.empty(), context(null));

        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofSeconds(120));
    }

    @Test
    void bashTimeoutSupportsSubSecondPolicyAndFormatsMilliseconds() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false),
                new CommandRunner.Result(-1, "partial", true));
        StandardTools.WriteToolset writer =
                writer(runner, SandboxPolicy.host(workspace).withMaxDuration(Duration.ofMillis(500)));

        ToolResult result = writer.bash("sleep 1", Optional.empty(), context(null));

        assertThat(runner.lastPolicy.maxDuration()).isEqualTo(Duration.ofMillis(500));
        assertThat(result.text()).contains("500ms").contains("partial");
    }

    @Test
    void bashTimeoutFormatsFractionalSeconds() {
        RecordingRunner runner = new RecordingRunner(
                new CommandRunner.Capabilities(false, false, false, false),
                new CommandRunner.Result(-1, "partial", true));
        StandardTools.WriteToolset writer =
                writer(runner, SandboxPolicy.host(workspace).withMaxDuration(Duration.ofMillis(1500)));

        ToolResult result = writer.bash("sleep 2", Optional.empty(), context(null));

        assertThat(result.text()).contains("1.5s").contains("partial");
    }

    @Test
    void hostRunnerUsesCommandWorkingDirectory() throws Exception {
        Path commandDir = Files.createDirectory(workspace.resolve("command-dir"));
        Path policyDir = Files.createDirectory(workspace.resolve("policy-dir"));
        String command = System.getProperty("os.name", "").toLowerCase().contains("win") ? "cd" : "pwd";

        CommandRunner.Result result = CommandRunner.host()
                .run(
                        new CommandRunner.Command(command, commandDir),
                        SandboxPolicy.host(policyDir),
                        CancellationToken.none(),
                        null);

        assertThat(result.exitCode()).isZero();
        assertThat(Path.of(result.output().trim()).toRealPath()).isEqualTo(commandDir.toRealPath());
    }

    private StandardTools.WriteToolset writer(CommandRunner runner, SandboxPolicy policy) {
        return new StandardTools.WriteToolset(workspace, true, policy, runner);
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
