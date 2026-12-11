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

import io.github.bubbletea007.ji.agent.JsonlSessionStore;
import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.session.SessionStore;

/** Auto-configures the optional {@code ji-agent} workspace and JSONL session store beans. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = "io.github.bubbletea007.ji.agent.Workspace")
@EnableConfigurationProperties(JiProperties.class)
public class JiWorkspaceAutoConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "ji.workspace", name = "path")
    @ConditionalOnMissingBean
    Workspace jiWorkspace(JiProperties properties) {
        JiProperties.WorkspaceProps ws = properties.workspace();
        Workspace.ToolsMode mode = switch (ws.tools()) {
            case ALL -> Workspace.ToolsMode.ALL;
            case READ_ONLY -> Workspace.ToolsMode.READ_ONLY;
            case NONE -> Workspace.ToolsMode.NONE;
        };
        Workspace workspace = Workspace.of(Path.of(ws.path()))
                .withTools(mode)
                .withConfine(ws.confine())
                .withLoadResources(ws.loadResources())
                .withFsyncSessions(properties.session().fsync())
                .withInheritFullBashEnv(ws.inheritFullBashEnv())
                .withBashEnvAllowlist(ws.bashEnvAllowlist());
        String sessDir = properties.session().dir();
        if (sessDir != null && !sessDir.isBlank()) {
            workspace = workspace.withSessionsDirectory(Path.of(sessDir));
        }
        return workspace;
    }

    @Bean
    @ConditionalOnProperty(prefix = "ji.session", name = "dir")
    @ConditionalOnMissingBean(SessionStore.class)
    SessionStore jiJsonlSessionStore(JiProperties properties, ObjectProvider<Workspace> workspace) {
        Path targetDir = Path.of(properties.session().dir()).toAbsolutePath().normalize();
        Workspace ws = workspace.getIfAvailable();
        if (ws != null && ws.sessionsDirectory().equals(targetDir)) return ws.sessionStore();
        return new JsonlSessionStore(targetDir, properties.session().fsync());
    }

    @Bean
    @ConditionalOnBean(Workspace.class)
    @ConditionalOnMissingBean(SessionStore.class)
    SessionStore jiWorkspaceSessionStore(Workspace workspace) {
        return workspace.sessionStore();
    }
}
