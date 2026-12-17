package io.github.bubbletea007.ji.agent;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.middleware.Skill;
import io.github.bubbletea007.ji.middleware.Skills;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillSourcesTest {

    @TempDir
    Path tempDir;

    @Test
    void workspaceSourceScansOnlyStandardAgentsSkillsDirAndSupportsLazyResources() throws Exception {
        Path wsRoot = tempDir.resolve("repo");
        Path standardSkill = wsRoot.resolve(".agents/skills/db-audit");
        Files.createDirectories(standardSkill.resolve("references"));
        Files.writeString(
                standardSkill.resolve("SKILL.md"),
                "---\nname: db-audit\ndescription: Audit database schemas.\n---\nInitial instructions.\n");
        Files.writeString(standardSkill.resolve("references/indexes.md"), "Prefer composite B-tree indexes.");
        // Nested SKILL.md inside references/ MUST NOT be discovered as a separate skill.
        Files.writeString(
                standardSkill.resolve("references/SKILL.md"),
                "---\nname: nested-ignore\ndescription: Should not be loaded.\n---\n");

        // Legacy .ji/skills directory is intentionally ignored under the unified .agents/skills standard.
        Path legacySkill = wsRoot.resolve(".ji/skills/legacy");
        Files.createDirectories(legacySkill);
        Files.writeString(legacySkill.resolve("SKILL.md"), "---\nname: legacy\ndescription: Ignored.\n---\n");

        Skills skills = Skills.from(SkillSources.workspace(wsRoot));
        assertThat(skills.all()).extracting(Skill::name).containsExactly("db-audit");

        Skill audit = skills.find("db-audit").orElseThrow();
        assertThat(audit.metadata().location()).isEqualTo(".agents/skills/db-audit/SKILL.md");
        assertThat(audit.metadata().baseDir()).isEqualTo(".agents/skills/db-audit");
        assertThat(audit.supportsResources()).isTrue();
        assertThat(audit.listResources()).extracting(Skill.Resource::path).contains("references/indexes.md");
        assertThat(audit.readResource("references/indexes.md", 8192)).contains("Prefer composite B-tree indexes.");

        // Lazy body loading reads fresh SKILL.md content without retaining body strings in heap at scan time.
        Files.writeString(
                standardSkill.resolve("SKILL.md"),
                "---\nname: db-audit\ndescription: Audit database schemas.\n---\nUpdated instructions.\n");
        assertThat(audit.loadBody()).isEqualTo("Updated instructions.");

        // Works seamlessly even when Workspace has ToolsMode.NONE!
        List<ChatModel.Request> captured = new ArrayList<>();
        ChatModel model = scriptedModel(
                captured,
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall("c1", Skills.ACTIVATE_TOOL_NAME, Map.of("name", "db-audit"))),
                assistantMsg(
                        StopReason.TOOL_USE,
                        Content.toolCall(
                                "c2",
                                Skills.READ_RESOURCE_TOOL_NAME,
                                Map.of("skill", "db-audit", "path", "references/indexes.md"))),
                assistantMsg(StopReason.STOP, Content.text("audited")));

        Agent agent =
                Agent.builder(model).plugin(Workspace.of(wsRoot).withoutTools()).build();
        assertThat(agent.tools())
                .extracting(AgentTool::name)
                .containsExactlyInAnyOrder(Skills.ACTIVATE_TOOL_NAME, Skills.READ_RESOURCE_TOOL_NAME);

        AgentResponse res = agent.run("audit my schema");
        assertThat(res.text()).isEqualTo("audited");
    }

    @Test
    void respectsGitignoreConfinesResourcesAndAllowsUnconfinedDirectoryLinksSafely() throws Exception {
        Path root = tempDir.resolve("skills-dir");
        Path visible = root.resolve("good-skill");
        Path ignored = root.resolve("ignored-skill");
        Files.createDirectories(visible.resolve("references"));
        Files.createDirectories(ignored);
        Files.writeString(root.resolve(".gitignore"), "ignored-skill/\n");
        Files.writeString(visible.resolve("SKILL.md"), "---\nname: good-skill\ndescription: Good.\n---\nBody.\n");
        Files.writeString(ignored.resolve("SKILL.md"), "---\nname: ignored-skill\ndescription: Ignored.\n---\nBody.\n");
        Files.write(visible.resolve("references/bin.dat"), new byte[] {1, 2, 0, 4});

        Path externalSecret = tempDir.resolve("external-secret.txt");
        Files.writeString(externalSecret, "TOP_SECRET");
        Files.createSymbolicLink(visible.resolve("references/escape.md"), externalSecret);

        // Unconfined directory source can follow symlinked skill folders (like ~/.agents/skills),
        // yet readResource MUST STILL confine strictly to each skill's real directory!
        Path externalSkill = tempDir.resolve("dotfiles/linked-skill");
        Files.createDirectories(externalSkill.resolve("references"));
        Files.writeString(
                externalSkill.resolve("SKILL.md"),
                "---\nname: linked-skill\ndescription: Linked.\n---\nLinked body.\n");
        Files.writeString(externalSkill.resolve("references/ok.md"), "inside linked");
        Files.createSymbolicLink(externalSkill.resolve("references/leak.md"), externalSecret);
        Files.createSymbolicLink(root.resolve("linked-skill"), externalSkill);

        // Confined mode rejects external symlinked skill
        Skills confined = Skills.from(SkillSources.directory(root, true));
        assertThat(confined.all()).extracting(Skill::name).containsExactly("good-skill");

        Skill good = confined.find("good-skill").orElseThrow();
        assertThat(good.listResources()).extracting(Skill.Resource::path).doesNotContain("references/escape.md");
        assertThatThrownBy(() -> good.readResource("references/escape.md", 8192))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("escapes workspace root");
        assertThatThrownBy(() -> good.readResource("references/bin.dat", 8192))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("binary");

        // Unconfined mode loads linked-skill, but STILL blocks references/leak.md escaping linked-skill!
        Skills unconfined = Skills.from(SkillSources.directory(root, false));
        assertThat(unconfined.all()).extracting(Skill::name).containsExactlyInAnyOrder("good-skill", "linked-skill");
        Skill linked = unconfined.find("linked-skill").orElseThrow();
        assertThat(linked.readResource("references/ok.md", 8192)).contains("inside linked");
        assertThatThrownBy(() -> linked.readResource("references/leak.md", 8192))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("escapes workspace root");
    }

    @Test
    void classpathSourceLoadsFromBothExplodedDirectoryAndJarArchive() throws Exception {
        // 1. Exploded directory on a URLClassLoader
        Path explodedRoot = tempDir.resolve("classes");
        Path explodedSkill = explodedRoot.resolve("bundled-skills/java-style");
        Files.createDirectories(explodedSkill.resolve("references"));
        Files.writeString(
                explodedSkill.resolve("SKILL.md"),
                "---\nname: java-style\ndescription: Java 21 conventions.\n---\nUse records.\n");
        Files.writeString(explodedSkill.resolve("references/style.md"), "4-space indentation.");

        // 2. Real JAR archive containing a packaged skill + bundled reference
        Path jarPath = tempDir.resolve("skills-bundle.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            writeJarEntry(
                    jos,
                    "bundled-skills/jar-skill/SKILL.md",
                    "---\nname: jar-skill\ndescription: Packaged inside a JAR.\n---\nJAR instructions.\n");
            writeJarEntry(jos, "bundled-skills/jar-skill/references/guide.md", "JAR reference content.");
        }

        try (URLClassLoader cl = new URLClassLoader(
                new URL[] {explodedRoot.toUri().toURL(), jarPath.toUri().toURL()},
                SkillSourcesTest.class.getClassLoader())) {
            Skills skills = Skills.from(SkillSources.classpath(cl, "bundled-skills"));
            assertThat(skills.all()).extracting(Skill::name).containsExactlyInAnyOrder("java-style", "jar-skill");

            Skill javaStyle = skills.find("java-style").orElseThrow();
            assertThat(javaStyle.metadata().location()).isEqualTo("classpath:bundled-skills/java-style/SKILL.md");
            assertThat(javaStyle.metadata().baseDir()).isEmpty();
            assertThat(javaStyle.loadBody()).isEqualTo("Use records.");
            assertThat(javaStyle.readResource("references/style.md", 8192)).contains("4-space indentation.");

            Skill jarSkill = skills.find("jar-skill").orElseThrow();
            assertThat(jarSkill.metadata().location()).isEqualTo("classpath:bundled-skills/jar-skill/SKILL.md");
            assertThat(jarSkill.metadata().baseDir()).isEmpty();
            assertThat(jarSkill.loadBody()).isEqualTo("JAR instructions.");
            assertThat(jarSkill.listResources())
                    .extracting(Skill.Resource::path)
                    .containsExactly("references/guide.md");
            assertThat(jarSkill.readResource("references/guide.md", 8192)).contains("JAR reference content.");
        }
    }

    private static void writeJarEntry(JarOutputStream jos, String name, String content) throws Exception {
        jos.putNextEntry(new JarEntry(name));
        jos.write(content.getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }

    private static Message.Assistant assistantMsg(StopReason reason, Content... blocks) {
        return new Message.Assistant(List.of(blocks), "stub", "stub-model", Usage.ZERO, reason, null);
    }

    private static ChatModel scriptedModel(List<ChatModel.Request> captured, Message.Assistant... responses) {
        Queue<Message.Assistant> queue = new ArrayDeque<>(List.of(responses));
        ModelInfo info = new ModelInfo("stub", "stub-model", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                captured.add(request);
                return queue.isEmpty() ? assistantMsg(StopReason.STOP, Content.text("ok")) : queue.poll();
            }
        };
    }
}
