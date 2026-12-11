package io.github.bubbletea007.ji.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.Interceptors;
import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Immutable, composable workspace bundle implementing {@link AgentPlugin}.
 *
 * <p>Mounts {@link StandardTools} and {@link WorkspaceResources} ({@code AGENTS.md}/{@code SKILL.md})
 * onto any {@link Agent.Builder}, provides a shared {@link JsonlSessionStore} per workspace, and
 * derives isolated child workspaces via {@link #resolve(String)}.
 *
 * <p>By default {@link #of(Path)} exposes {@link ToolsMode#READ_ONLY} path-confined file tools; opt
 * in explicitly via {@link #allTools(Path)} or {@link #withTools(ToolsMode)} ({@link ToolsMode#ALL})
 * to expose {@code write}, {@code edit}, and the non-OS-sandboxed {@code bash} tool.
 */
public final class Workspace implements AgentPlugin {
    public enum ToolsMode {
        ALL,
        READ_ONLY,
        NONE
    }

    private record Config(
            Path path,
            Path customSessionsDir,
            ToolsMode toolsMode,
            boolean confine,
            boolean loadResources,
            boolean fsyncSessions,
            boolean inheritFullBashEnv,
            Set<String> bashEnvAllowlist) {

        Config {
            path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
            customSessionsDir = customSessionsDir == null
                    ? null
                    : customSessionsDir.toAbsolutePath().normalize();
            toolsMode = Objects.requireNonNull(toolsMode, "toolsMode");
            bashEnvAllowlist = bashEnvAllowlist == null ? Set.of() : Set.copyOf(bashEnvAllowlist);
        }

        Config withTools(ToolsMode mode) {
            return new Config(
                    path,
                    customSessionsDir,
                    mode,
                    confine,
                    loadResources,
                    fsyncSessions,
                    inheritFullBashEnv,
                    bashEnvAllowlist);
        }

        Config withConfine(boolean value) {
            return new Config(
                    path,
                    customSessionsDir,
                    toolsMode,
                    value,
                    loadResources,
                    fsyncSessions,
                    inheritFullBashEnv,
                    bashEnvAllowlist);
        }

        Config withLoadResources(boolean value) {
            return new Config(
                    path,
                    customSessionsDir,
                    toolsMode,
                    confine,
                    value,
                    fsyncSessions,
                    inheritFullBashEnv,
                    bashEnvAllowlist);
        }

        Config withSessionsDirectory(Path directory) {
            return new Config(
                    path,
                    Objects.requireNonNull(directory, "directory"),
                    toolsMode,
                    confine,
                    loadResources,
                    fsyncSessions,
                    inheritFullBashEnv,
                    bashEnvAllowlist);
        }

        Config withFsyncSessions(boolean value) {
            return new Config(
                    path,
                    customSessionsDir,
                    toolsMode,
                    confine,
                    loadResources,
                    value,
                    inheritFullBashEnv,
                    bashEnvAllowlist);
        }

        Config withBashEnvAllowlist(Set<String> values) {
            return new Config(
                    path,
                    customSessionsDir,
                    toolsMode,
                    confine,
                    loadResources,
                    fsyncSessions,
                    inheritFullBashEnv,
                    values);
        }

        Config withInheritFullBashEnv(boolean value) {
            return new Config(
                    path, customSessionsDir, toolsMode, confine, loadResources, fsyncSessions, value, bashEnvAllowlist);
        }
    }

    private final Config config;
    private volatile JsonlSessionStore cachedStore;

    private Workspace(Config config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /** Creates a workspace defaulting to confined {@link ToolsMode#READ_ONLY} file tools. */
    public static Workspace of(Path path) {
        return new Workspace(new Config(path, null, ToolsMode.READ_ONLY, true, true, false, false, Set.of()));
    }

    public static Workspace readOnly(Path path) {
        return of(path);
    }

    /** Creates a workspace explicitly opting into {@link ToolsMode#ALL} (including non-OS-sandboxed {@code bash}). */
    public static Workspace allTools(Path path) {
        return new Workspace(new Config(path, null, ToolsMode.ALL, true, true, false, false, Set.of()));
    }

    public Path path() {
        return config.path();
    }

    public Path sessionsDirectory() {
        return config.customSessionsDir() != null
                ? config.customSessionsDir()
                : config.path().resolve(".ji/sessions");
    }

    public ToolsMode toolsMode() {
        return config.toolsMode();
    }

    public boolean confine() {
        return config.confine();
    }

    public boolean loadResources() {
        return config.loadResources();
    }

    public boolean fsyncSessions() {
        return config.fsyncSessions();
    }

    public boolean inheritFullBashEnv() {
        return config.inheritFullBashEnv();
    }

    public Set<String> bashEnvAllowlist() {
        return config.bashEnvAllowlist();
    }

    public Workspace withTools(ToolsMode mode) {
        return new Workspace(config.withTools(mode));
    }

    public Workspace allTools() {
        return withTools(ToolsMode.ALL);
    }

    public Workspace readOnly() {
        return withTools(ToolsMode.READ_ONLY);
    }

    public Workspace withoutTools() {
        return withTools(ToolsMode.NONE);
    }

    public Workspace withConfine(boolean confine) {
        return new Workspace(config.withConfine(confine));
    }

    public Workspace withLoadResources(boolean loadResources) {
        return new Workspace(config.withLoadResources(loadResources));
    }

    public Workspace withSessionsDirectory(Path directory) {
        return new Workspace(config.withSessionsDirectory(directory));
    }

    /** Enables or disables {@code fsync} on the workspace's {@link JsonlSessionStore} (default {@code false}). */
    public Workspace withFsyncSessions(boolean fsync) {
        return new Workspace(config.withFsyncSessions(fsync));
    }

    /** Explicitly allows specific sensitive environment variable names to pass through to {@code bash}. */
    public Workspace withBashEnvAllowlist(String... variableNames) {
        return withBashEnvAllowlist(variableNames == null ? List.of() : Arrays.asList(variableNames));
    }

    /** Explicitly allows specific sensitive environment variable names to pass through to {@code bash}. */
    public Workspace withBashEnvAllowlist(Collection<String> variableNames) {
        Set<String> merged = new LinkedHashSet<>(config.bashEnvAllowlist());
        if (variableNames != null) {
            for (String v : variableNames) {
                if (v != null && !v.isBlank()) merged.add(v);
            }
        }
        return new Workspace(config.withBashEnvAllowlist(merged));
    }

    /** Opts out of default secret environment scrubbing for {@code bash} (default {@code false}). */
    public Workspace withInheritFullBashEnv(boolean inherit) {
        return new Workspace(config.withInheritFullBashEnv(inherit));
    }

    /** Derives an isolated child workspace under {@code <path>/<name>} (and {@code <sessionsDir>/<name>}). */
    public Workspace resolve(String name) {
        JsonlSessionStore.validateIdentifier(name, "workspace name");
        Path childSessions =
                config.customSessionsDir() != null ? config.customSessionsDir().resolve(name) : null;
        return new Workspace(new Config(
                config.path().resolve(name),
                childSessions,
                config.toolsMode(),
                config.confine(),
                config.loadResources(),
                config.fsyncSessions(),
                config.inheritFullBashEnv(),
                config.bashEnvAllowlist()));
    }

    public WorkspaceResources resources() {
        return WorkspaceResources.discover(path());
    }

    public JsonlSessionStore sessionStore() {
        JsonlSessionStore s = cachedStore;
        if (s != null) return s;
        synchronized (this) {
            if (cachedStore == null) cachedStore = new JsonlSessionStore(sessionsDirectory(), fsyncSessions());
            return cachedStore;
        }
    }

    /** Creates a {@link SessionManager.Builder} pre-bound to {@link #sessionStore()} and {@link #path()}. */
    public SessionManager.Builder sessions(Agent agent) {
        return SessionManager.builder(Objects.requireNonNull(agent, "agent"), sessionStore())
                .cwd(path().toString());
    }

    /**
     * Returns an {@link AgentInterceptor} that offloads oversized text tool outputs under
     * {@code .ji/artifacts/} inside this workspace and returns the workspace-relative path so
     * {@code read}/{@code grep} can inspect them directly.
     */
    public AgentInterceptor offloadToolOutput(int maxChars) {
        return Interceptors.offloadToolOutput(maxChars, (call, fullText) -> {
            Path base = WorkspaceFs.realOrNormalized(path());
            Path artifactsDir = WorkspaceFs.resolve(path(), ".ji/artifacts", true);
            Files.createDirectories(artifactsDir);
            Path realArtifacts = artifactsDir.toRealPath();
            if (!realArtifacts.startsWith(base)) {
                throw new JiException(
                        JiException.Code.TOOL, "Artifacts directory escapes workspace root: " + artifactsDir);
            }
            String tool = sanitizeFilename(call.toolCall().name());
            String id = sanitizeFilename(call.toolCall().id());
            Path file = realArtifacts.resolve(tool + "-" + id + ".txt");
            WorkspaceFs.writeUtf8NoFollow(file, fullText);
            return base.relativize(file).toString().replace('\\', '/');
        });
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null || raw.isBlank()) return "output";
        String cleaned = raw.replaceAll("[^a-zA-Z0-9._-]", "_");
        return cleaned.length() <= 64 ? cleaned : cleaned.substring(0, 64);
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        switch (config.toolsMode()) {
            case ALL -> builder.tools(StandardTools.all(path(), confine(), inheritFullBashEnv(), bashEnvAllowlist()));
            case READ_ONLY -> builder.tools(StandardTools.readOnly(path(), confine()));
            case NONE -> {}
        }
        if (config.loadResources()) WorkspaceResources.discover(path()).configure(builder);
    }
}
