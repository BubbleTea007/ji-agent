package io.github.bubbletea007.ji.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.JiException;

/**
 * Declarative execution policy handed to a {@link CommandRunner}.
 *
 * <p>This type expresses <strong>what the caller requires</strong>, not what the current process
 * can guarantee. A runner that cannot honour a requested dimension must fail closed in
 * {@link #validate(SandboxPolicy, CommandRunner.Capabilities)} rather than silently downgrade.
 *
 * <p>Empty {@code writableRoots}/{@code readOnlyRoots} mean "no filesystem restriction requested".
 * {@link NetworkAccess#ALLOW} is the default and preserves the historical {@code bash} behaviour.
 *
 * <p>{@link #workingDirectory()} is the policy's default directory. The actual process directory is
 * {@link CommandRunner.Command#workingDirectory()}, which {@code StandardTools.bash} binds to the
 * effective workspace path.
 */
public record SandboxPolicy(
        Path workingDirectory,
        Set<Path> writableRoots,
        Set<Path> readOnlyRoots,
        NetworkAccess network,
        boolean inheritEnvironment,
        Set<String> environmentAllowlist,
        Duration maxDuration) {

    public enum NetworkAccess {
        DENY,
        ALLOW
    }

    public SandboxPolicy {
        workingDirectory = Objects.requireNonNull(workingDirectory, "workingDirectory")
                .toAbsolutePath()
                .normalize();
        writableRoots = normalize(writableRoots);
        readOnlyRoots = normalize(readOnlyRoots);
        network = network == null ? NetworkAccess.ALLOW : network;
        environmentAllowlist = environmentAllowlist == null ? Set.of() : Set.copyOf(environmentAllowlist);
        maxDuration = maxDuration == null ? Duration.ofSeconds(60) : maxDuration;
        if (maxDuration.isZero() || maxDuration.isNegative()) {
            throw new IllegalArgumentException("maxDuration must be positive");
        }
    }

    /** Unconfined host policy: no filesystem restriction, network allowed, best-effort env filtering. */
    public static SandboxPolicy host(Path workingDirectory) {
        return new SandboxPolicy(
                workingDirectory, Set.of(), Set.of(), NetworkAccess.ALLOW, false, Set.of(), Duration.ofSeconds(60));
    }

    public SandboxPolicy withWorkingDirectory(Path directory) {
        return new SandboxPolicy(
                directory,
                writableRoots,
                readOnlyRoots,
                network,
                inheritEnvironment,
                environmentAllowlist,
                maxDuration);
    }

    public SandboxPolicy withNetwork(NetworkAccess access) {
        return new SandboxPolicy(
                workingDirectory,
                writableRoots,
                readOnlyRoots,
                access,
                inheritEnvironment,
                environmentAllowlist,
                maxDuration);
    }

    public SandboxPolicy withWritableRoots(Collection<Path> roots) {
        return new SandboxPolicy(
                workingDirectory,
                normalize(roots),
                readOnlyRoots,
                network,
                inheritEnvironment,
                environmentAllowlist,
                maxDuration);
    }

    public SandboxPolicy withReadOnlyRoots(Collection<Path> roots) {
        return new SandboxPolicy(
                workingDirectory,
                writableRoots,
                normalize(roots),
                network,
                inheritEnvironment,
                environmentAllowlist,
                maxDuration);
    }

    public SandboxPolicy withEnvironment(boolean inherit, Collection<String> allowlist) {
        return new SandboxPolicy(
                workingDirectory,
                writableRoots,
                readOnlyRoots,
                network,
                inherit,
                allowlist == null ? Set.of() : Set.copyOf(allowlist),
                maxDuration);
    }

    public SandboxPolicy withMaxDuration(Duration duration) {
        return new SandboxPolicy(
                workingDirectory,
                writableRoots,
                readOnlyRoots,
                network,
                inheritEnvironment,
                environmentAllowlist,
                duration);
    }

    public boolean requiresFilesystemIsolation() {
        return !writableRoots.isEmpty() || !readOnlyRoots.isEmpty();
    }

    public boolean requiresNetworkIsolation() {
        return network == NetworkAccess.DENY;
    }

    /**
     * Fails closed when the runner cannot enforce a dimension the policy explicitly requires.
     * Environment filtering is intentionally not validated: it is a best-effort hygiene measure,
     * never an isolation boundary.
     */
    static void validate(SandboxPolicy policy, CommandRunner.Capabilities capabilities) {
        if (policy.requiresNetworkIsolation() && !capabilities.networkIsolation()) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "CommandRunner cannot enforce network=" + policy.network() + "; capabilities=" + capabilities);
        }
        if (policy.requiresFilesystemIsolation() && !capabilities.filesystemIsolation()) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "CommandRunner cannot enforce filesystem roots "
                            + policy.writableRoots()
                            + " / "
                            + policy.readOnlyRoots()
                            + "; capabilities=" + capabilities);
        }
    }

    private static Set<Path> normalize(Collection<Path> roots) {
        if (roots == null || roots.isEmpty()) return Set.of();
        LinkedHashSet<Path> normalized = new LinkedHashSet<>();
        for (Path root : roots) {
            if (root != null) normalized.add(root.toAbsolutePath().normalize());
        }
        return Set.copyOf(normalized);
    }
}
