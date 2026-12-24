package io.github.bubbletea007.ji.workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.middleware.Interceptors;

/**
 * Pure immutable workspace {@link AgentPlugin}.
 *
 * <p>Mounts {@link StandardTools} and workspace project instructions ({@code AGENTS.md}/{@code CLAUDE.md})
 * onto any {@link Agent.Builder}, provides artifact offloading under {@code .ji/artifacts/}, and
 * derives isolated child workspaces via {@link #resolve(String)}.
 *
 * <p>By default {@link #of(Path)} exposes confined {@link ToolsMode#READ_ONLY} file tools; opt in
 * explicitly via {@link #allTools(Path)} or {@link #withTools(ToolsMode)} ({@link ToolsMode#ALL})
 * to expose {@code write}, {@code edit}, and {@code bash}.
 *
 * <p><b>Persistence &amp; skills:</b> Local JSONL persistence ({@link JsonlSessionStore}) is bundled
 * in this module; Agent Skills live in {@code ji-skills} ({@code Skills} / {@code SkillSources}).
 * Compose them explicitly alongside {@code Workspace} when needed.
 */
public final class Workspace implements AgentPlugin {
    private static final Pattern VALID_CHILD_NAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?");

    public enum ToolsMode {
        ALL,
        READ_ONLY,
        NONE
    }

    private record Config(
            Path path,
            ToolsMode toolsMode,
            boolean confine,
            boolean loadResources,
            CommandRunner commandRunner,
            SandboxPolicy sandboxPolicy) {
        Config {
            path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
            toolsMode = Objects.requireNonNull(toolsMode, "toolsMode");
            commandRunner = commandRunner == null ? CommandRunner.host() : commandRunner;
            sandboxPolicy = sandboxPolicy == null ? SandboxPolicy.host() : sandboxPolicy;
        }
    }

    private final Config config;

    private Workspace(Config config) {
        this.config = config;
    }

    /** Creates a workspace defaulting to confined {@link ToolsMode#READ_ONLY} file tools. */
    public static Workspace of(Path path) {
        return new Workspace(
                new Config(path, ToolsMode.READ_ONLY, true, true, CommandRunner.host(), SandboxPolicy.host()));
    }

    public static Workspace readOnly(Path path) {
        return of(path);
    }

    /** Creates a workspace explicitly opting into {@link ToolsMode#ALL}, including {@code bash} (not an OS sandbox). */
    public static Workspace allTools(Path path) {
        return new Workspace(new Config(path, ToolsMode.ALL, true, true, CommandRunner.host(), SandboxPolicy.host()));
    }

    public Path path() {
        return config.path();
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

    public boolean inheritFullBashEnv() {
        return config.sandboxPolicy().inheritEnvironment();
    }

    public Set<String> bashEnvAllowlist() {
        return config.sandboxPolicy().environmentAllowlist();
    }

    public CommandRunner commandRunner() {
        return config.commandRunner();
    }

    public SandboxPolicy sandboxPolicy() {
        return config.sandboxPolicy();
    }

    public Workspace withTools(ToolsMode mode) {
        return new Workspace(new Config(
                config.path(),
                mode,
                config.confine(),
                config.loadResources(),
                config.commandRunner(),
                config.sandboxPolicy()));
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
        return new Workspace(new Config(
                config.path(),
                config.toolsMode(),
                confine,
                config.loadResources(),
                config.commandRunner(),
                config.sandboxPolicy()));
    }

    public Workspace withLoadResources(boolean loadResources) {
        return new Workspace(new Config(
                config.path(),
                config.toolsMode(),
                config.confine(),
                loadResources,
                config.commandRunner(),
                config.sandboxPolicy()));
    }

    public Workspace withCommandRunner(CommandRunner runner) {
        return new Workspace(new Config(
                config.path(),
                config.toolsMode(),
                config.confine(),
                config.loadResources(),
                runner,
                config.sandboxPolicy()));
    }

    public Workspace withSandboxPolicy(SandboxPolicy policy) {
        return new Workspace(new Config(
                config.path(),
                config.toolsMode(),
                config.confine(),
                config.loadResources(),
                config.commandRunner(),
                policy));
    }

    /** Derives an isolated child workspace under {@code <path>/<name>}, inheriting runner and policy. */
    public Workspace resolve(String name) {
        Objects.requireNonNull(name, "workspace name");
        if (name.isBlank() || !VALID_CHILD_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "Invalid workspace name (allowed [A-Za-z0-9._-], no leading/trailing punctuation): " + name);
        }
        Path childPath = WorkspaceFs.resolve(config.path(), name, true);
        return new Workspace(new Config(
                childPath,
                config.toolsMode(),
                config.confine(),
                config.loadResources(),
                config.commandRunner(),
                config.sandboxPolicy()));
    }

    /**
     * Returns an {@link AgentInterceptor} that offloads oversized text tool outputs under
     * {@code .ji/artifacts/} inside this workspace and returns the workspace-relative path.
     */
    public AgentInterceptor offloadToolOutput(int maxChars) {
        Path root = config.path();
        return Interceptors.offloadToolOutput(maxChars, (call, fullText) -> {
            Path base = WorkspaceFs.realOrNormalized(root);
            Path artifactsDir = WorkspaceFs.resolve(root, ".ji/artifacts", true);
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
        if (raw == null || raw.isBlank()) {
            return "output-" + Integer.toHexString(System.identityHashCode(new Object()));
        }
        String cleaned = raw.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.length() <= 64) return cleaned;
        String hash = Integer.toHexString(raw.hashCode());
        return cleaned.substring(0, 64 - 1 - hash.length()) + "-" + hash;
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        switch (config.toolsMode()) {
            case ALL ->
                builder.tools(StandardTools.all(
                        config.path(), config.confine(), config.commandRunner(), config.sandboxPolicy()));
            case READ_ONLY -> builder.tools(StandardTools.readOnly(config.path(), config.confine()));
            case NONE -> {}
        }
        if (config.loadResources()) WorkspaceResources.discover(config.path()).configure(builder);
    }
}
