package io.github.bubbletea007.ji.agent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.middleware.Skills;

/**
 * Lightweight {@link AgentPlugin} discovering workspace-scoped context files
 * ({@code AGENTS.md}/{@code CLAUDE.md} inside the workspace root, never escaping parent directories)
 * and Agent Skills under {@code .agents/skills} backed by {@link Skills}.
 */
public final class WorkspaceResources implements AgentPlugin {
    private static final long MAX_RESOURCE_BYTES = 512 * 1024;

    public record ContextFile(Path path, String content) {}

    private final Path workspace;
    private final List<ContextFile> contextFiles;
    private final Skills skills;

    private WorkspaceResources(Path workspace, List<ContextFile> contextFiles, Skills skills) {
        this.workspace = workspace;
        this.contextFiles = List.copyOf(contextFiles);
        this.skills = Objects.requireNonNull(skills, "skills");
    }

    /** Discovers {@code AGENTS.md}/{@code CLAUDE.md} and {@code .agents/skills} inside {@code workspace}. */
    public static WorkspaceResources discover(Path workspace) {
        return discover(workspace, true);
    }

    /** Discovers workspace context files and optionally {@code .agents/skills}. */
    public static WorkspaceResources discover(Path workspace, boolean loadSkills) {
        Path root =
                Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        List<ContextFile> contexts = discoverContextFiles(root);
        Skills skills = loadSkills ? Skills.from(SkillSources.workspace(root)) : Skills.empty();
        return new WorkspaceResources(root, contexts, skills);
    }

    public Path workspace() {
        return workspace;
    }

    public List<ContextFile> contextFiles() {
        return contextFiles;
    }

    /** Returns the discovered {@link Skills} catalog for {@code .agents/skills}. */
    public Skills skills() {
        return skills;
    }

    /** Formats discovered context files ({@code AGENTS.md}/{@code CLAUDE.md}) as a system prompt addendum. */
    public String renderContextPromptSection() {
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

    /** Formats discovered context files and skill catalog as a combined system prompt addendum. */
    public String renderSystemPromptSection() {
        String contextSection = renderContextPromptSection();
        String skillSection = skills.renderCatalog();
        if (contextSection.isEmpty()) return skillSection;
        if (skillSection.isEmpty()) return contextSection;
        return contextSection + "\n\n" + skillSection;
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        String contextSection = renderContextPromptSection();
        if (!contextSection.isEmpty()) builder.appendSystemPrompt(contextSection);
        skills.configure(builder);
    }

    private static List<ContextFile> discoverContextFiles(Path workspace) {
        Path root = WorkspaceFs.realOrNormalized(workspace);
        List<ContextFile> out = new ArrayList<>();
        for (String candidate : List.of("AGENTS.md", "CLAUDE.md")) {
            Path file = workspace.resolve(candidate);
            Path target = WorkspaceFs.resolveConfinedRegularFile(root, file, true);
            if (target != null) {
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
