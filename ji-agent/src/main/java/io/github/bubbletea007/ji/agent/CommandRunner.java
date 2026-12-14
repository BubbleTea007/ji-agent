package io.github.bubbletea007.ji.agent;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;

/**
 * Pluggable execution backend for {@link StandardTools}'s {@code bash} tool.
 *
 * <p>The built-in {@link #host()} runner executes commands with the current user's full authority:
 * it is <strong>not</strong> an OS sandbox, it does not confine the filesystem, and environment
 * scrubbing is a best-effort denylist. Implementations that delegate to containers, MicroVMs or an
 * external execution service must report their real capabilities so that a stricter
 * {@link SandboxPolicy} fails closed instead of silently degrading.
 *
 * <p>Implementations must honour {@code cancellation} (abort promptly and release resources) and
 * {@code policy.maxDuration()}, and must cap captured output.
 */
public interface CommandRunner {

    /** What this runner can actually enforce. Must not over-claim. */
    Capabilities capabilities();

    /**
     * Executes {@code command}. Implementations should throw {@link io.github.bubbletea007.ji.ai.JiException}
     * with {@code ABORTED} on cancellation and {@code TOOL} on execution failure.
     */
    Result run(Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress);

    /**
     * A single command line and its actual working directory. The command working directory is
     * authoritative for process execution; {@link SandboxPolicy#workingDirectory()} is the policy
     * default used when constructing the command.
     */
    record Command(String commandLine, Path workingDirectory) {
        public Command {
            Objects.requireNonNull(commandLine, "commandLine");
            Objects.requireNonNull(workingDirectory, "workingDirectory");
        }
    }

    /** Captured result of one command execution. */
    record Result(int exitCode, String output, boolean timedOut) {
        public Result {
            output = output == null ? "" : output;
        }
    }

    /** Declared isolation dimensions. A {@code false} dimension must never be assumed. */
    record Capabilities(
            boolean filesystemIsolation,
            boolean networkIsolation,
            boolean environmentIsolation,
            boolean resourceLimits) {
        public static final Capabilities HOST = new Capabilities(false, false, false, false);
    }

    /** The default runner: current-user process execution, no OS isolation. */
    static CommandRunner host() {
        return HostCommandRunner.INSTANCE;
    }
}
