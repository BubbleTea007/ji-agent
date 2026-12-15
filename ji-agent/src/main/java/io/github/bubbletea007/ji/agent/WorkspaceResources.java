package io.github.bubbletea007.ji.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentPlugin;

/**
 * Lightweight {@link AgentPlugin} discovering workspace-scoped context files
 * ({@code AGENTS.md}/{@code CLAUDE.md} inside the workspace root, never escaping parent directories)
 * and skills ({@code SKILL.md} with YAML frontmatter).
 */
public final class WorkspaceResources implements AgentPlugin {
    private static final long MAX_RESOURCE_BYTES = 512 * 1024;

    public record ContextFile(Path path, String content) {}

    public record Skill(String name, String description, Path file) {}

    private final Path workspace;
    private final List<ContextFile> contextFiles;
    private final List<Skill> skills;

    private WorkspaceResources(Path workspace, List<ContextFile> contextFiles, List<Skill> skills) {
        this.workspace = workspace;
        this.contextFiles = List.copyOf(contextFiles);
        this.skills = List.copyOf(skills);
    }

    /** Discovers {@code AGENTS.md}/{@code CLAUDE.md} and skills ({@code .ji/skills}, {@code .agents/skills}). */
    public static WorkspaceResources discover(Path workspace) {
        Path root =
                Objects.requireNonNull(workspace, "workspace").toAbsolutePath().normalize();
        List<ContextFile> contexts = discoverContextFiles(root);
        List<Skill> skills = discoverSkills(root, List.of(root.resolve(".ji/skills"), root.resolve(".agents/skills")));
        return new WorkspaceResources(root, contexts, skills);
    }

    public Path workspace() {
        return workspace;
    }

    public List<ContextFile> contextFiles() {
        return contextFiles;
    }

    public List<Skill> skills() {
        return skills;
    }

    /** Formats discovered context files and skill catalog as a system prompt addendum. */
    public String renderSystemPromptSection() {
        StringBuilder sb = new StringBuilder();
        for (ContextFile cf : contextFiles) {
            if (!sb.isEmpty()) sb.append("\n\n");
            Path display = cf.path().startsWith(workspace) ? workspace.relativize(cf.path()) : cf.path();
            sb.append("# Project Context (")
                    .append(display.toString().replace('\\', '/'))
                    .append(")\n")
                    .append(cf.content().trim());
        }
        if (!skills.isEmpty()) {
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append("# Available Skills\n");
            for (Skill s : skills) {
                sb.append("- **").append(s.name()).append("**");
                if (!s.description().isBlank()) sb.append(": ").append(s.description());
                sb.append(" (`")
                        .append(workspace.relativize(s.file()).toString().replace('\\', '/'))
                        .append("`)\n");
            }
        }
        return sb.toString().trim();
    }

    @Override
    public void configure(Agent.Builder builder) {
        String section = renderSystemPromptSection();
        if (!section.isEmpty()) builder.appendSystemPrompt(section);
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

    private static List<Skill> discoverSkills(Path workspace, List<Path> roots) {
        Path realRoot = WorkspaceFs.realOrNormalized(workspace);
        Map<String, Skill> byName = new LinkedHashMap<>();
        for (Path dir : roots) {
            if (!Files.isDirectory(dir)) continue;
            Path realDir = WorkspaceFs.realOrNormalized(dir);
            if (!realDir.startsWith(realRoot)) continue;
            try (Stream<Path> walk = Files.walk(dir, 3)) {
                List<Path> skillFiles = walk.filter(
                                p -> p.getFileName().toString().equals("SKILL.md"))
                        .sorted(Comparator.comparing(Path::toString))
                        .toList();
                for (Path file : skillFiles) {
                    Path target = WorkspaceFs.resolveConfinedRegularFile(realRoot, file, true);
                    if (target == null) continue;
                    Skill skill = parseSkill(file, target);
                    if (skill != null) byName.putIfAbsent(skill.name(), skill);
                }
            } catch (IOException | UncheckedIOException ignored) {
            }
        }
        return List.copyOf(byName.values());
    }

    private static Skill parseSkill(Path logicalFile, Path verifiedTarget) {
        try {
            String raw = WorkspaceFs.readUtf8NoFollowBounded(verifiedTarget, MAX_RESOURCE_BYTES);
            if (raw == null) return null;
            Map<String, String> fm = parseFrontmatter(raw);
            String fallbackName = logicalFile.getParent() != null
                    ? logicalFile.getParent().getFileName().toString()
                    : "skill";
            String name = fm.getOrDefault("name", fallbackName);
            String desc = fm.getOrDefault("description", "");
            return new Skill(name, desc, logicalFile);
        } catch (IOException | JiException e) {
            return null;
        }
    }

    private static Map<String, String> parseFrontmatter(String text) {
        if (text == null || !(text.startsWith("---\n") || text.startsWith("---\r\n"))) return Map.of();
        int start = text.indexOf('\n') + 1;
        int end = text.indexOf("\n---", start);
        if (end < 0) return Map.of();
        Map<String, String> map = new LinkedHashMap<>();
        for (String line : text.substring(start, end).split("\\R")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if (v.length() >= 2
                        && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
                    v = v.substring(1, v.length() - 1);
                }
                if (!k.isEmpty()) map.put(k, v);
            }
        }
        return map;
    }
}
