package io.github.bubbletea007.ji.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.middleware.Interceptors;
import io.github.bubbletea007.ji.middleware.Skills;
import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Immutable, composable workspace bundle implementing {@link AgentPlugin}.
 *
 * <p>Mounts {@link StandardTools}, workspace context files ({@code AGENTS.md}/{@code CLAUDE.md}),
 * and {@code .agents/skills} ({@link Skills}) onto any {@link Agent.Builder}, provides a shared
 * {@link JsonlSessionStore} per workspace, and derives isolated child workspaces via {@link #resolve(String)}.
 *
 * <p>By default {@link #of(Path)} exposes {@link ToolsMode#READ_ONLY} path-confined file tools; opt
 * in explicitly via {@link #allTools(Path)} or {@link #withTools(ToolsMode)} ({@link ToolsMode#ALL})
 * to expose {@code write}, {@code edit}, and {@code bash}.
 *
 * <p><b>Security:</b> {@code confine} covers file tools only. {@code bash} delegates to a
 * {@link CommandRunner} — the default {@link CommandRunner#host()} executes with the current user's
 * full authority (filesystem, network, credentials on disk) and performs only best-effort environment
 * filtering. Multi-tenant or untrusted workloads must supply a real isolation backend via
 * {@link #withCommandRunner(CommandRunner)} and a matching {@link #withSandboxPolicy(SandboxPolicy)}.
 * See {@code docs/reference/security-model.md}.
 */
public final class Workspace implements AgentPlugin {
    public enum ToolsMode {
        ALL,
        READ_ONLY,
        NONE
    }

    private final Path path;
    private final Path customSessionsDir;
    private final ToolsMode toolsMode;
    private final boolean confine;
    private final boolean loadResources;
    private final boolean loadSkills;
    private final boolean fsyncSessions;
    private final CommandRunner commandRunner;
    private final SandboxPolicy sandboxPolicy;
    private volatile JsonlSessionStore cachedStore;

    private Workspace(
            Path path,
            Path customSessionsDir,
            ToolsMode toolsMode,
            boolean confine,
            boolean loadResources,
            boolean loadSkills,
            boolean fsyncSessions,
            CommandRunner commandRunner,
            SandboxPolicy sandboxPolicy) {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        this.customSessionsDir = customSessionsDir == null
                ? null
                : customSessionsDir.toAbsolutePath().normalize();
        this.toolsMode = Objects.requireNonNull(toolsMode, "toolsMode");
        this.confine = confine;
        this.loadResources = loadResources;
        this.loadSkills = loadSkills;
        this.fsyncSessions = fsyncSessions;
        this.commandRunner = commandRunner == null ? CommandRunner.host() : commandRunner;
        this.sandboxPolicy = sandboxPolicy == null ? SandboxPolicy.host() : sandboxPolicy;
    }

    private Workspace copy(
            Path path,
            Path customSessionsDir,
            ToolsMode toolsMode,
            boolean confine,
            boolean loadResources,
            boolean loadSkills,
            boolean fsyncSessions,
            CommandRunner commandRunner,
            SandboxPolicy sandboxPolicy) {
        return new Workspace(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    /** Creates a workspace defaulting to confined {@link ToolsMode#READ_ONLY} file tools. */
    public static Workspace of(Path path) {
        return new Workspace(
                path, null, ToolsMode.READ_ONLY, true, true, true, false, CommandRunner.host(), SandboxPolicy.host());
    }

    public static Workspace readOnly(Path path) {
        return of(path);
    }

    /** Creates a workspace explicitly opting into {@link ToolsMode#ALL}, including {@code bash} (not an OS sandbox). */
    public static Workspace allTools(Path path) {
        return new Workspace(
                path, null, ToolsMode.ALL, true, true, true, false, CommandRunner.host(), SandboxPolicy.host());
    }

    public Path path() {
        return path;
    }

    public Path sessionsDirectory() {
        return customSessionsDir != null ? customSessionsDir : path.resolve(".ji/sessions");
    }

    public ToolsMode toolsMode() {
        return toolsMode;
    }

    public boolean confine() {
        return confine;
    }

    public boolean loadResources() {
        return loadResources;
    }

    public boolean loadSkills() {
        return loadSkills;
    }

    public boolean fsyncSessions() {
        return fsyncSessions;
    }

    public boolean inheritFullBashEnv() {
        return sandboxPolicy.inheritEnvironment();
    }

    public Set<String> bashEnvAllowlist() {
        return sandboxPolicy.environmentAllowlist();
    }

    /** The runner used by {@code bash}; defaults to {@link CommandRunner#host()}. */
    public CommandRunner commandRunner() {
        return commandRunner;
    }

    /** The policy passed to {@link #commandRunner()}; defaults to {@link SandboxPolicy#host()}. */
    public SandboxPolicy sandboxPolicy() {
        return sandboxPolicy;
    }

    public Workspace withTools(ToolsMode mode) {
        return copy(
                path,
                customSessionsDir,
                mode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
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
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    public Workspace withLoadResources(boolean loadResources) {
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    /**
     * Controls whether {@link #configure(Agent.Builder)} mounts {@code .agents/skills} via
     * {@link io.github.bubbletea007.ji.middleware.Skills} (default {@code true}). Disable when
     * composing workspace skills into a separate multi-source {@code Skills} plugin.
     */
    public Workspace withLoadSkills(boolean loadSkills) {
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    public Workspace withSessionsDirectory(Path directory) {
        return copy(
                path,
                Objects.requireNonNull(directory, "directory"),
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    /** Enables or disables {@code fsync} on the workspace's {@link JsonlSessionStore} (default {@code false}). */
    public Workspace withFsyncSessions(boolean fsync) {
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsync,
                commandRunner,
                sandboxPolicy);
    }

    /** Replaces the {@code bash} execution backend. The default is the local, non-sandboxed host runner. */
    public Workspace withCommandRunner(CommandRunner runner) {
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                runner,
                sandboxPolicy);
    }

    /** Replaces the {@link SandboxPolicy} passed to the {@code bash} runner. */
    public Workspace withSandboxPolicy(SandboxPolicy policy) {
        return copy(
                path,
                customSessionsDir,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                policy);
    }

    /**
     * Derives an isolated child workspace under {@code <path>/<name>} (and
     * {@code <sessionsDir>/<name>}). The child inherits the command runner and sandbox policy.
     */
    public Workspace resolve(String name) {
        JsonlSessionStore.validateIdentifier(name, "workspace name");
        Path childSessions = customSessionsDir != null ? customSessionsDir.resolve(name) : null;
        return copy(
                path.resolve(name),
                childSessions,
                toolsMode,
                confine,
                loadResources,
                loadSkills,
                fsyncSessions,
                commandRunner,
                sandboxPolicy);
    }

    /** Discovers {@code .agents/skills} inside this workspace (or {@link Skills#empty()} when disabled). */
    public Skills skills() {
        return loadSkills ? Skills.from(SkillSources.workspace(path)) : Skills.empty();
    }

    public JsonlSessionStore sessionStore() {
        JsonlSessionStore s = cachedStore;
        if (s != null) return s;
        synchronized (this) {
            if (cachedStore == null) cachedStore = new JsonlSessionStore(sessionsDirectory(), fsyncSessions);
            return cachedStore;
        }
    }

    /** Creates a {@link SessionManager.Builder} pre-bound to {@link #sessionStore()} and {@link #path()}. */
    public SessionManager.Builder sessions(Agent agent) {
        return SessionManager.builder(Objects.requireNonNull(agent, "agent"), sessionStore())
                .cwd(path.toString());
    }

    /**
     * Returns an {@link AgentInterceptor} that offloads oversized text tool outputs under
     * {@code .ji/artifacts/} inside this workspace and returns the workspace-relative path so
     * {@code read}/{@code grep} can inspect them directly.
     */
    public AgentInterceptor offloadToolOutput(int maxChars) {
        return Interceptors.offloadToolOutput(maxChars, (call, fullText) -> {
            Path base = WorkspaceFs.realOrNormalized(path);
            Path artifactsDir = WorkspaceFs.resolve(path, ".ji/artifacts", true);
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
        switch (toolsMode) {
            case ALL -> builder.tools(StandardTools.all(path, confine, commandRunner, sandboxPolicy));
            case READ_ONLY -> builder.tools(StandardTools.readOnly(path, confine));
            case NONE -> {}
        }
        if (loadResources) WorkspaceResources.discover(path, loadSkills).configure(builder);
    }
}
