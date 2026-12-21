package io.github.bubbletea007.ji.spring;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.skills.Skill;
import io.github.bubbletea007.ji.skills.Skills;
import io.github.bubbletea007.ji.workspace.Workspace;

import static org.assertj.core.api.Assertions.assertThat;

class JiSkillsAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JiModelsAutoConfiguration.class,
                    JiWorkspaceAutoConfiguration.class,
                    JiSessionJsonlAutoConfiguration.class,
                    JiSkillsAutoConfiguration.class,
                    JiMcpAutoConfiguration.class,
                    JiAutoConfiguration.class));

    @Test
    void loadsClasspathAndBeanSkillsWithoutJiAgentOnClasspath() {
        Skill inlineBean = Skill.of("inline-bean", "Registered as a Spring bean.", "Bean instructions.");
        runner.withClassLoader(new FilteredClassLoader(Workspace.class))
                .withBean(ChatModel.class, JiSkillsAutoConfigurationTest::stubModel)
                .withBean(Skill.class, () -> inlineBean)
                .withPropertyValues("ji.skills.locations[0]=classpath*:test-skills/", "ji.skills.slash-commands=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    Skills skills = ctx.getBean(Skills.class);
                    assertThat(skills.all())
                            .extracting(Skill::name)
                            .containsExactlyInAnyOrder("inline-bean", "spring-guide");
                    assertThat(skills.slashCommandsEnabled()).isTrue();

                    Skill cp = skills.find("spring-guide").orElseThrow();
                    assertThat(cp.loadBody()).contains("Read `references/beans.md`");
                    assertThat(cp.readResource("references/beans.md", 8192))
                            .isPresent()
                            .get()
                            .asString()
                            .contains("@ConditionalOnMissingBean");

                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.tools())
                            .extracting(AgentTool::name)
                            .containsExactlyInAnyOrder(Skills.ACTIVATE_TOOL_NAME, Skills.READ_RESOURCE_TOOL_NAME);
                    assertThat(agent.systemPrompt())
                            .contains("<name>spring-guide</name>")
                            .contains("<name>inline-bean</name>");
                });
    }

    @Test
    void unifiesWorkspaceAndClasspathSkillsWithoutDuplicationAndWorkspaceWinsPrecedence(@TempDir Path wsDir)
            throws Exception {
        Path wsSkill = wsDir.resolve(".agents/skills/spring-guide");
        Files.createDirectories(wsSkill);
        Files.writeString(
                wsSkill.resolve("SKILL.md"),
                "---\nname: spring-guide\ndescription: Project override for spring-guide.\n---\nWorkspace override body.\n");
        Files.writeString(wsDir.resolve("AGENTS.md"), "Workspace AGENTS rule.");

        runner.withBean(ChatModel.class, JiSkillsAutoConfigurationTest::stubModel)
                .withPropertyValues("ji.workspace.path=" + wsDir, "ji.skills.locations[0]=classpath*:test-skills/")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    Skills skills = ctx.getBean(Skills.class);
                    assertThat(skills.all()).extracting(Skill::name).containsExactly("spring-guide");
                    assertThat(skills.find("spring-guide").orElseThrow().loadBody())
                            .isEqualTo("Workspace override body.");
                    assertThat(skills.diagnostics()).anyMatch(d -> d.message().contains("Duplicate skill"));

                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.tools()).extracting(AgentTool::name).containsExactly(Skills.ACTIVATE_TOOL_NAME);
                    // Only one <available_skills> section in the system prompt, alongside AGENTS.md
                    String sys = agent.systemPrompt();
                    assertThat(sys).contains("Workspace AGENTS rule.");
                    assertThat(sys.indexOf("<available_skills>"))
                            .isNotNegative()
                            .isEqualTo(sys.lastIndexOf("<available_skills>"));
                });
    }

    @Test
    void strictModeAndFailFastCollisionSurfaceJiConfigurationExceptionForFailureAnalyzer() {
        Skill dup = Skill.of("spring-guide", "Duplicate bean.", "dup");
        runner.withBean(ChatModel.class, JiSkillsAutoConfigurationTest::stubModel)
                .withBean(Skill.class, () -> dup)
                .withPropertyValues(
                        "ji.skills.locations[0]=classpath*:test-skills/", "ji.skills.collision-policy=fail-fast")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    Throwable failure = ctx.getStartupFailure();
                    assertThat(failure).hasRootCauseInstanceOf(JiConfigurationException.class);
                    FailureAnalysis analysis = new JiFailureAnalyzer().analyze(failure);
                    assertThat(analysis).isNotNull();
                    assertThat(analysis.getDescription()).contains("Duplicate skill 'spring-guide'");
                    assertThat(analysis.getAction()).contains("ji.skills.strict=false");
                });
    }

    @Test
    void disablesSkillsWhenConfiguredFalse(@TempDir Path wsDir) throws Exception {
        Path wsSkill = wsDir.resolve(".agents/skills/review");
        Files.createDirectories(wsSkill);
        Files.writeString(wsSkill.resolve("SKILL.md"), "---\nname: review\ndescription: Review.\n---\nBody.\n");

        runner.withBean(ChatModel.class, JiSkillsAutoConfigurationTest::stubModel)
                .withPropertyValues("ji.workspace.path=" + wsDir, "ji.skills.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(Skills.class);
                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.tools()).isEmpty();
                    assertThat(agent.systemPrompt()).doesNotContain("<available_skills>");
                });
    }

    @Test
    void invalidWorkspacePathIsWrappedAsJiConfigurationException() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JiSkillsAutoConfiguration.class))
                .withBean(ChatModel.class, JiSkillsAutoConfigurationTest::stubModel)
                .withPropertyValues("ji.workspace.path=bad\u0000path")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    Throwable failure = ctx.getStartupFailure();
                    assertThat(failure).hasRootCauseInstanceOf(JiConfigurationException.class);
                    FailureAnalysis analysis = new JiFailureAnalyzer().analyze(failure);
                    assertThat(analysis).isNotNull();
                    assertThat(analysis.getDescription()).contains("Invalid ji.workspace.path");
                    assertThat(analysis.getAction()).contains("ji.workspace.path");
                });
    }

    private static ChatModel stubModel() {
        ModelInfo info = new ModelInfo("stub", "stub-model", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                return new Message.Assistant(
                        List.of(Content.text("ok")), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null);
            }
        };
    }
}
