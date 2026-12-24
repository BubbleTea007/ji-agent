package io.github.bubbletea007.ji.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;

/**
 * Package-private {@link AgentPlugin} discovering workspace-scoped project context files
 * ({@code AGENTS.md}/{@code CLAUDE.md} inside the workspace root, never escaping parent directories).
 */
final class WorkspaceResources implements AgentPlugin {
    private static final long MAX_RESOURCE_BYTES = 512 * 1024;

    record ContextFile(Path path, String content) {}

    private final Path workspace;
    private final List<ContextFile> contextFiles;

    private WorkspaceResources(Path workspace, List<ContextFile> contextFiles) {
        this.workspace = workspace;
        this.contextFiles = List.copyOf(contextFiles);
    }

    static WorkspaceResources discover(Path workspace) {
        Path root =
                Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        return new WorkspaceResources(root, discoverContextFiles(root));
    }

    Path workspace() {
        return workspace;
    }

    List<ContextFile> contextFiles() {
        return contextFiles;
    }

    String renderContextPromptSection() {
        StringBuilder sb = new StringBuilder();
        for (ContextFile cf : contextFiles) {
            if (!sb.isEmpty()) sb.append("\n\n");
            Path display = cf.path().startsWith(workspace) ? workspace.relativize(cf.path()) : cf.path();
            sb.append("# Project Context (")
                    .append(display.toString().replace('\\', '/'))
                    .append(")\n")
                    .append(cf.content().trim());
        }
        return sb.toString().trim();
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        String contextSection = renderContextPromptSection();
        if (!contextSection.isEmpty()) builder.appendSystemPrompt(contextSection);
    }

    private static List<ContextFile> discoverContextFiles(Path workspace) {
        Path root = WorkspaceFs.realOrNormalized(workspace);
        List<ContextFile> out = new ArrayList<>();
        Set<Path> seenRealTargets = new HashSet<>();
        for (String candidate : List.of("AGENTS.md", "CLAUDE.md")) {
            Path file = workspace.resolve(candidate);
            Path target = WorkspaceFs.resolveConfinedRegularFile(root, file, true);
            if (target != null) {
                Path realTarget = WorkspaceFs.realOrNormalized(target);
                if (!seenRealTargets.add(realTarget)) continue;
                try {
                    String text = WorkspaceFs.readUtf8NoFollowBounded(target, MAX_RESOURCE_BYTES);
                    if (text != null && !text.isBlank()) out.add(new ContextFile(file, text));
                } catch (IOException | JiException ignored) {
                }
            }
        }
        return out;
    }
}
