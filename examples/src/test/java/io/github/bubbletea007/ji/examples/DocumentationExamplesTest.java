package io.github.bubbletea007.ji.examples;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.agent.SkillSources;
import io.github.bubbletea007.ji.middleware.Skills;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises offline runnable documentation examples, validates the official integration
 * {@code SKILL.md}, and verifies all relative Markdown links across {@code README*} and
 * {@code docs/} on every {@code ./mvnw verify} build.
 */
class DocumentationExamplesTest {
    private static final Pattern MD_LINK = Pattern.compile("\\[[^\\]]*\\]\\(([^)]+)\\)");
    private static final Pattern HTML_HREF_SRC = Pattern.compile("(?:href|src|srcset)=\"([^\"]+)\"");

    @Test
    void quickstartOfflineExampleRunsCleanly() {
        assertDoesNotThrow(() -> QuickstartOfflineExample.main(new String[0]));
    }

    @Test
    void durableApprovalAndCustomJsonSessionStoreExampleRunsCleanly() {
        assertDoesNotThrow(() -> DurableApprovalWorkflowExample.main(new String[0]));
    }

    @Test
    void codeModeEvalBenchmarkExampleRunsCleanly() {
        assertDoesNotThrow(() -> CodeModeEvalBenchmarkExample.main(new String[0]));
    }

    @Test
    void officialIntegrationSkillValidatesWithZeroDiagnostics() {
        Path repoRoot = resolveRepoRoot();
        Skills skills = Skills.from(SkillSources.directory(repoRoot.resolve("docs/skill")));
        assertTrue(skills.find("ji-agent").isPresent(), "Expected official 'ji-agent' skill to be discovered");
        assertTrue(
                skills.diagnostics().isEmpty(),
                () -> "Expected zero SKILL.md diagnostics, found: " + skills.diagnostics());
    }

    @Test
    void allRelativeDocumentationLinksResolveOnDisk() throws IOException {
        Path repoRoot = resolveRepoRoot();
        List<Path> mdFiles = new ArrayList<>();
        for (String rootDoc :
                List.of("README.md", "README.zh-CN.md", "CONTRIBUTING.md", "SECURITY.md", "examples/README.md")) {
            Path p = repoRoot.resolve(rootDoc);
            assertTrue(Files.isRegularFile(p), "Missing root doc: " + p);
            mdFiles.add(p);
        }
        try (Stream<Path> walk = Files.walk(repoRoot.resolve("docs"))) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .forEach(mdFiles::add);
        }

        List<String> broken = new ArrayList<>();
        for (Path mdFile : mdFiles) {
            String content = stripFencedCodeBlocks(Files.readString(mdFile));
            checkTargets(repoRoot, mdFile, MD_LINK.matcher(content), broken);
            checkTargets(repoRoot, mdFile, HTML_HREF_SRC.matcher(content), broken);
        }
        assertTrue(broken.isEmpty(), () -> "Broken documentation links:\n" + String.join("\n", broken));
    }

    private static void checkTargets(Path repoRoot, Path mdFile, Matcher matcher, List<String> broken) {
        while (matcher.find()) {
            String raw = matcher.group(1).trim();
            if (raw.isEmpty()
                    || raw.startsWith("#")
                    || raw.startsWith("http://")
                    || raw.startsWith("https://")
                    || raw.startsWith("mailto:")) {
                continue;
            }
            int hash = raw.indexOf('#');
            String pathPart = hash >= 0 ? raw.substring(0, hash).trim() : raw;
            if (pathPart.isEmpty()) continue;
            Path resolved = mdFile.getParent().resolve(pathPart).normalize();
            if (!Files.exists(resolved)) {
                broken.add(repoRoot.relativize(mdFile) + " -> " + raw);
            }
        }
    }

    private static String stripFencedCodeBlocks(String markdown) {
        StringBuilder out = new StringBuilder();
        boolean inFence = false;
        for (String line : markdown.split("\n", -1)) {
            if (line.trim().startsWith("```")) {
                inFence = !inFence;
                continue;
            }
            if (!inFence) out.append(line).append('\n');
        }
        return out.toString();
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("README.md")) && Files.isDirectory(cwd.resolve("docs"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.isRegularFile(parent.resolve("README.md"))) {
            return parent;
        }
        throw new IllegalStateException("Could not locate repository root from " + cwd);
    }
}
