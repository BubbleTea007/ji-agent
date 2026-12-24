package io.github.bubbletea007.ji.workspace;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.SecretRedactor;

/**
 * Default {@link CommandRunner}: executes {@code /bin/sh -c} (or {@code cmd.exe /c}) as the current
 * user with stdin detached to {@code /dev/null} (or {@code NUL}). No filesystem confinement, no
 * network isolation; environment scrubbing is a best-effort denylist, not a security boundary.
 */
final class HostCommandRunner implements CommandRunner {
    static final HostCommandRunner INSTANCE = new HostCommandRunner();
    static final int MAX_OUTPUT_CHARS = 50_000;

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final File DEV_NULL = new File(IS_WINDOWS ? "NUL" : "/dev/null");

    private HostCommandRunner() {}

    @Override
    public Capabilities capabilities() {
        return Capabilities.HOST;
    }

    @Override
    @SuppressWarnings("try")
    public Result run(
            Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress) {
        Objects.requireNonNull(command, "command");
        SandboxPolicy effectivePolicy = policy == null ? SandboxPolicy.host() : policy;
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        SandboxPolicy.validate(effectivePolicy, capabilities());
        cancel.throwIfCancelled();

        ProcessBuilder builder = IS_WINDOWS
                ? new ProcessBuilder("cmd.exe", "/c", command.commandLine())
                : new ProcessBuilder("/bin/sh", "-c", command.commandLine());
        builder.directory(command.workingDirectory().toFile())
                .redirectInput(ProcessBuilder.Redirect.from(DEV_NULL))
                .redirectErrorStream(true);
        if (!effectivePolicy.inheritEnvironment()) {
            SecretRedactor.scrubEnvironment(builder.environment(), effectivePolicy.environmentAllowlist());
        }

        Process process = null;
        AtomicBoolean readerClosed = new AtomicBoolean();
        CompletableFuture<String> outputFuture = new CompletableFuture<>();
        try {
            process = builder.start();
            Process started = process;
            OutputCapture capture = new OutputCapture();
            Thread.ofVirtual().name("ji-bash-reader").start(() -> {
                try {
                    readCappedStream(started, capture, progress, readerClosed);
                } finally {
                    outputFuture.complete(capture.snapshot());
                }
            });

            long timeoutMillis = Math.max(1, effectivePolicy.maxDuration().toMillis());
            try (CancellationToken.Subscription ignored = cancel.onCancel(() -> killProcessTree(started))) {
                boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
                if (cancel.isCancelled()) {
                    killProcessTree(process);
                    throw new JiException(JiException.Code.ABORTED, "Command aborted");
                }
                if (!finished) {
                    killProcessTree(process);
                    String partial = awaitOutput(outputFuture, capture, 1);
                    return new Result(-1, partial, true);
                }
                String output = awaitOutput(outputFuture, capture, 2);
                return new Result(process.exitValue(), output, false);
            }
        } catch (InterruptedException e) {
            if (process != null) killProcessTree(process);
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Command interrupted", e);
        } catch (IOException e) {
            if (process != null) killProcessTree(process);
            throw new JiException(JiException.Code.TOOL, "Failed to execute command: " + e.getMessage(), e);
        } finally {
            readerClosed.set(true);
            if (process != null && !outputFuture.isDone()) {
                try {
                    process.getInputStream().close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String awaitOutput(CompletableFuture<String> future, OutputCapture capture, long seconds) {
        try {
            return future.get(seconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            return capture.snapshot();
        }
    }

    private static void readCappedStream(
            Process process, OutputCapture capture, Consumer<String> progress, AtomicBoolean readerClosed) {
        try (InputStreamReader reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            char[] chunk = new char[4096];
            int read;
            while ((read = reader.read(chunk)) != -1) {
                String emitted = capture.append(chunk, read);
                if (emitted != null && progress != null && !readerClosed.get()) {
                    try {
                        progress.accept(emitted);
                    } catch (RuntimeException ignored) {
                        // Observer errors must never abort command output capture.
                    }
                }
            }
        } catch (IOException ignored) {
            // Stream closed by process termination; return whatever was captured.
        }
    }

    private static void killProcessTree(Process process) {
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
        }
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // Best effort.
        }
        try {
            process.getInputStream().close();
        } catch (IOException ignored) {
            // Best effort to unblock reader thread if a reparented grandchild inherited stdout.
        }
        try {
            process.waitFor(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class OutputCapture {
        private final StringBuilder buffer = new StringBuilder();
        private long dropped;

        synchronized String append(char[] chunk, int read) {
            int remaining = MAX_OUTPUT_CHARS - buffer.length();
            if (remaining > 0) {
                int take = Math.min(remaining, read);
                if (take > 0 && take < read && Character.isHighSurrogate(chunk[take - 1])) {
                    take--;
                }
                buffer.append(chunk, 0, take);
                dropped += read - take;
                return take > 0 ? new String(chunk, 0, take) : null;
            }
            dropped += read;
            return null;
        }

        synchronized String snapshot() {
            if (dropped <= 0) return buffer.toString();
            return buffer + "\n... [truncated " + dropped + " chars]";
        }
    }
}
