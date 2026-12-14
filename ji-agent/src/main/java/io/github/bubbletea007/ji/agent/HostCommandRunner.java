package io.github.bubbletea007.ji.agent;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;

/**
 * Default {@link CommandRunner}: executes {@code /bin/sh -c} (or {@code cmd.exe /c}) as the current
 * user. No filesystem confinement, no network isolation; environment scrubbing is a best-effort
 * denylist, not a security boundary.
 */
final class HostCommandRunner implements CommandRunner {
    static final HostCommandRunner INSTANCE = new HostCommandRunner();

    private static final int MAX_OUTPUT_CHARS = 50_000;
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final Set<String> SENSITIVE_ENV_PREFIXES =
            Set.of("OPENAI_", "ANTHROPIC_", "GEMINI_", "GOOGLE_API_", "AWS_", "AZURE_", "GCP_");
    private static final Set<String> SENSITIVE_ENV_SUBSTRINGS =
            Set.of("API_KEY", "TOKEN", "SECRET", "PASSWORD", "PASSWD", "PRIVATE_KEY", "CREDENTIAL");

    private HostCommandRunner() {}

    @Override
    public Capabilities capabilities() {
        return Capabilities.HOST;
    }

    @Override
    public Result run(
            Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress) {
        cancellation.throwIfCancelled();
        ProcessBuilder builder = IS_WINDOWS
                ? new ProcessBuilder("cmd.exe", "/c", command.commandLine())
                : new ProcessBuilder("/bin/sh", "-c", command.commandLine());
        builder.directory(command.workingDirectory().toFile()).redirectErrorStream(true);
        if (!policy.inheritEnvironment()) {
            scrubSensitiveEnv(builder.environment(), policy.environmentAllowlist());
        }

        Process process = null;
        try {
            process = builder.start();
            Process started = process;
            CompletableFuture<String> outputFuture = new CompletableFuture<>();
            Thread.ofVirtual()
                    .name("ji-bash-reader")
                    .start(() -> outputFuture.complete(readCappedStream(started, progress)));

            long timeoutMillis = Math.max(1, policy.maxDuration().toMillis());
            try (CancellationToken.Subscription ignored = cancellation.onCancel(() -> killProcessTree(started))) {
                boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
                if (cancellation.isCancelled()) {
                    killProcessTree(process);
                    throw new JiException(JiException.Code.ABORTED, "Command aborted");
                }
                if (!finished) {
                    killProcessTree(process);
                    String partial = outputFuture
                            .completeOnTimeout("", 1, TimeUnit.SECONDS)
                            .join();
                    return new Result(-1, partial, true);
                }
                String output =
                        outputFuture.completeOnTimeout("", 2, TimeUnit.SECONDS).join();
                return new Result(process.exitValue(), output, false);
            }
        } catch (InterruptedException e) {
            if (process != null) killProcessTree(process);
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Command interrupted", e);
        } catch (IOException e) {
            if (process != null) killProcessTree(process);
            throw new JiException(JiException.Code.TOOL, "Failed to execute command: " + e.getMessage(), e);
        }
    }

    private static String readCappedStream(Process process, Consumer<String> progress) {
        StringBuilder buffer = new StringBuilder();
        long dropped = 0;
        try (InputStreamReader reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            char[] chunk = new char[4096];
            int read;
            while ((read = reader.read(chunk)) != -1) {
                int remaining = MAX_OUTPUT_CHARS - buffer.length();
                if (remaining > 0) {
                    int take = Math.min(remaining, read);
                    if (progress != null) progress.accept(new String(chunk, 0, take));
                    buffer.append(chunk, 0, take);
                    dropped += read - take;
                } else {
                    dropped += read;
                }
            }
        } catch (IOException ignored) {
            // Stream closed by process termination; return whatever was captured.
        }
        if (dropped > 0) buffer.append("\n... [truncated ").append(dropped).append(" chars]");
        return buffer.toString();
    }

    private static void killProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // Best effort.
        }
        process.destroyForcibly();
    }

    static void scrubSensitiveEnv(Map<String, String> env, Set<String> allowlist) {
        Set<String> allowedUpper = new HashSet<>();
        if (allowlist != null) {
            for (String allowed : allowlist) {
                if (allowed != null) allowedUpper.add(allowed.toUpperCase(Locale.ROOT));
            }
        }
        env.keySet().removeIf(name -> {
            if (name == null) return false;
            String upper = name.toUpperCase(Locale.ROOT);
            if (allowedUpper.contains(upper)) return false;
            for (String prefix : SENSITIVE_ENV_PREFIXES) {
                if (upper.startsWith(prefix)) return true;
            }
            for (String substring : SENSITIVE_ENV_SUBSTRINGS) {
                if (upper.contains(substring)) return true;
            }
            return false;
        });
    }
}
