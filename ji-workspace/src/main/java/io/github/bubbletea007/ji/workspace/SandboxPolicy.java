package io.github.bubbletea007.ji.workspace;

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
 * {@link NetworkAccess#ALLOW} is the default. The working directory is carried per-invocation on
 * {@link CommandRunner.Command#workingDirectory()}.
 */
public final class SandboxPolicy {

    public enum NetworkAccess {
        DENY,
        ALLOW
    }

    private final Set<Path> writableRoots;
    private final Set<Path> readOnlyRoots;
    private final NetworkAccess network;
    private final boolean inheritEnvironment;
    private final Set<String> environmentAllowlist;
    private final Duration maxDuration;

    private SandboxPolicy(
            Set<Path> writableRoots,
            Set<Path> readOnlyRoots,
            NetworkAccess network,
            boolean inheritEnvironment,
            Set<String> environmentAllowlist,
            Duration maxDuration) {
        this.writableRoots = normalize(writableRoots);
        this.readOnlyRoots = normalize(readOnlyRoots);
        this.network = network == null ? NetworkAccess.ALLOW : network;
        this.inheritEnvironment = inheritEnvironment;
        this.environmentAllowlist = environmentAllowlist == null ? Set.of() : Set.copyOf(environmentAllowlist);
        this.maxDuration = maxDuration == null ? Duration.ofSeconds(60) : maxDuration;
        if (this.maxDuration.isZero() || this.maxDuration.isNegative()) {
            throw new IllegalArgumentException("maxDuration must be positive");
        }
    }

    /** Unconfined host policy: no filesystem restriction, network allowed, best-effort env filtering. */
    public static SandboxPolicy host() {
        return new SandboxPolicy(Set.of(), Set.of(), NetworkAccess.ALLOW, false, Set.of(), Duration.ofSeconds(60));
    }

    public Set<Path> writableRoots() {
        return writableRoots;
    }

    public Set<Path> readOnlyRoots() {
        return readOnlyRoots;
    }

    public NetworkAccess network() {
        return network;
    }

    public boolean inheritEnvironment() {
        return inheritEnvironment;
    }

    public Set<String> environmentAllowlist() {
        return environmentAllowlist;
    }

    public Duration maxDuration() {
        return maxDuration;
    }

    public SandboxPolicy withNetwork(NetworkAccess access) {
        return new SandboxPolicy(
                writableRoots, readOnlyRoots, access, inheritEnvironment, environmentAllowlist, maxDuration);
    }

    public SandboxPolicy withWritableRoots(Collection<Path> roots) {
        return new SandboxPolicy(
                normalize(roots), readOnlyRoots, network, inheritEnvironment, environmentAllowlist, maxDuration);
    }

    public SandboxPolicy withReadOnlyRoots(Collection<Path> roots) {
        return new SandboxPolicy(
                writableRoots, normalize(roots), network, inheritEnvironment, environmentAllowlist, maxDuration);
    }

    public SandboxPolicy withEnvironment(boolean inherit, Collection<String> allowlist) {
        return new SandboxPolicy(
                writableRoots,
                readOnlyRoots,
                network,
                inherit,
                allowlist == null ? Set.of() : Set.copyOf(allowlist),
                maxDuration);
    }

    public SandboxPolicy withMaxDuration(Duration duration) {
        return new SandboxPolicy(
                writableRoots, readOnlyRoots, network, inheritEnvironment, environmentAllowlist, duration);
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
    public static void validate(SandboxPolicy policy, CommandRunner.Capabilities capabilities) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(capabilities, "capabilities");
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SandboxPolicy that)) return false;
        return inheritEnvironment == that.inheritEnvironment
                && Objects.equals(writableRoots, that.writableRoots)
                && Objects.equals(readOnlyRoots, that.readOnlyRoots)
                && network == that.network
                && Objects.equals(environmentAllowlist, that.environmentAllowlist)
                && Objects.equals(maxDuration, that.maxDuration);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                writableRoots, readOnlyRoots, network, inheritEnvironment, environmentAllowlist, maxDuration);
    }

    @Override
    public String toString() {
        return "SandboxPolicy[writableRoots=" + writableRoots + ", readOnlyRoots=" + readOnlyRoots + ", network="
                + network + ", inheritEnvironment=" + inheritEnvironment + ", environmentAllowlist="
                + environmentAllowlist + ", maxDuration=" + maxDuration + "]";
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
