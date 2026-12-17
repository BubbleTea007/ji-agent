package io.github.bubbletea007.ji.spring;

import java.nio.file.Path;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import io.github.bubbletea007.ji.agent.CommandRunner;
import io.github.bubbletea007.ji.agent.JsonlSessionStore;
import io.github.bubbletea007.ji.agent.SandboxPolicy;
import io.github.bubbletea007.ji.agent.SkillSources;
import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.middleware.Skill;
import io.github.bubbletea007.ji.session.SessionStore;

/** Auto-configures the optional {@code ji-agent} workspace and JSONL session store beans. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = "io.github.bubbletea007.ji.agent.Workspace")
@EnableConfigurationProperties(JiProperties.class)
public class JiWorkspaceAutoConfiguration {

    @Bean
    @Conditional(JiAutoConfiguration.OnWorkspacePathCondition.class)
    @ConditionalOnMissingBean
    Workspace jiWorkspace(
            JiProperties properties,
            ObjectProvider<CommandRunner> commandRunner,
            ObjectProvider<SandboxPolicy> sandboxPolicy) {
        JiProperties.WorkspaceProps ws = properties.workspace();
        Workspace.ToolsMode mode = switch (ws.tools()) {
            case ALL -> Workspace.ToolsMode.ALL;
            case READ_ONLY -> Workspace.ToolsMode.READ_ONLY;
            case NONE -> Workspace.ToolsMode.NONE;
        };
        Path path = Path.of(ws.path().trim());
        Workspace workspace = Workspace.of(path)
                .withTools(mode)
                .withConfine(ws.confine())
                .withLoadResources(ws.loadResources())
                .withLoadSkills(false)
                .withFsyncSessions(properties.session().fsync());
        SandboxPolicy policy = sandboxPolicy.getIfAvailable();
        if (policy == null) {
            policy = SandboxPolicy.host().withEnvironment(ws.inheritFullBashEnv(), ws.bashEnvAllowlist());
        }
        workspace = workspace.withSandboxPolicy(policy);
        CommandRunner runner = commandRunner.getIfAvailable();
        if (runner != null) workspace = workspace.withCommandRunner(runner);
        String sessDir = properties.session().dir();
        if (sessDir != null && !sessDir.isBlank()) {
            workspace = workspace.withSessionsDirectory(Path.of(sessDir.trim()));
        }
        return workspace;
    }

    @Bean
    @Conditional(JiAutoConfiguration.OnSessionDirCondition.class)
    @ConditionalOnMissingBean(SessionStore.class)
    SessionStore jiJsonlSessionStore(JiProperties properties, ObjectProvider<Workspace> workspace) {
        Path targetDir =
                Path.of(properties.session().dir().trim()).toAbsolutePath().normalize();
        Workspace ws = workspace.getIfAvailable();
        if (ws != null && ws.sessionsDirectory().equals(targetDir)) return ws.sessionStore();
        return new JsonlSessionStore(targetDir, properties.session().fsync());
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @ConditionalOnBean(Workspace.class)
    @ConditionalOnProperty(prefix = "ji.skills", name = "enabled", havingValue = "true", matchIfMissing = true)
    Skill.Source jiWorkspaceSkillSource(Workspace workspace, JiProperties properties) {
        if (!properties.workspace().loadResources() || workspace.loadSkills()) {
            return () -> Skill.LoadResult.EMPTY;
        }
        return SkillSources.workspace(workspace.path());
    }

    @Bean
    @ConditionalOnBean(Workspace.class)
    @ConditionalOnMissingBean(SessionStore.class)
    SessionStore jiWorkspaceSessionStore(Workspace workspace) {
        return workspace.sessionStore();
    }
}
