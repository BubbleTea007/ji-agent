package io.github.bubbletea007.ji.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.Interceptors;
import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Immutable, composable workspace bundle implementing {@link AgentPlugin}.
 *
 * <p>Mounts workspace-confined {@link StandardTools} and {@link WorkspaceResources}
 * ({@code AGENTS.md}/{@code SKILL.md}) onto any {@link Agent.Builder}, provides a shared
 * {@link JsonlSessionStore} per workspace, and derives isolated child workspaces via {@link #resolve(String)}.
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
    private volatile JsonlSessionStore cachedStore;

    private Workspace(Path path, Path customSessionsDir, ToolsMode toolsMode, boolean confine, boolean loadResources) {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        this.customSessionsDir = customSessionsDir == null
                ? null
                : customSessionsDir.toAbsolutePath().normalize();
        this.toolsMode = Objects.requireNonNull(toolsMode, "toolsMode");
        this.confine = confine;
        this.loadResources = loadResources;
    }

    public static Workspace of(Path path) {
        return new Workspace(path, null, ToolsMode.ALL, true, true);
    }

    public static Workspace readOnly(Path path) {
        return of(path).readOnly();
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

    public Workspace tools(ToolsMode mode) {
        return new Workspace(path, customSessionsDir, mode, confine, loadResources);
    }

    public Workspace readOnly() {
        return tools(ToolsMode.READ_ONLY);
    }

    public Workspace withoutTools() {
        return tools(ToolsMode.NONE);
    }

    public Workspace confine(boolean confine) {
        return new Workspace(path, customSessionsDir, toolsMode, confine, loadResources);
    }

    public Workspace loadResources(boolean loadResources) {
        return new Workspace(path, customSessionsDir, toolsMode, confine, loadResources);
    }

    public Workspace sessionsDirectory(Path directory) {
        return new Workspace(path, Objects.requireNonNull(directory, "directory"), toolsMode, confine, loadResources);
    }

    /** Derives an isolated child workspace under {@code <path>/<name>} (and {@code <sessionsDir>/<name>}). */
    public Workspace resolve(String name) {
        JsonlSessionStore.validateIdentifier(name, "workspace name");
        Path childSessions = customSessionsDir != null ? customSessionsDir.resolve(name) : null;
        return new Workspace(path.resolve(name), childSessions, toolsMode, confine, loadResources);
    }

    public WorkspaceResources resources() {
        return WorkspaceResources.discover(path);
    }

    public JsonlSessionStore sessionStore() {
        JsonlSessionStore s = cachedStore;
        if (s != null) return s;
        synchronized (this) {
            if (cachedStore == null) cachedStore = new JsonlSessionStore(sessionsDirectory());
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
     * {@code read_file}/{@code grep} can inspect them directly.
     */
    public AgentInterceptor offloadToolOutput(int maxChars) {
        Path artifactsDir = path.resolve(".ji/artifacts");
        return Interceptors.offloadToolOutput(maxChars, (call, fullText) -> {
            Files.createDirectories(artifactsDir);
            String tool = sanitizeFilename(call.toolCall().name());
            String id = sanitizeFilename(call.toolCall().id());
            Path file = artifactsDir.resolve(tool + "-" + id + ".txt");
            Files.writeString(file, fullText, StandardCharsets.UTF_8);
            return path.relativize(file).toString().replace('\\', '/');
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
            case ALL -> builder.tools(StandardTools.all(path, confine));
            case READ_ONLY -> builder.tools(StandardTools.readOnly(path, confine));
            case NONE -> {}
        }
        if (loadResources) WorkspaceResources.discover(path).configure(builder);
    }
}
