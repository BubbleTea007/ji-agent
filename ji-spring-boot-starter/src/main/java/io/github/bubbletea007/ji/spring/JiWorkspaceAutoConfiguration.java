package io.github.bubbletea007.ji.spring;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import io.github.bubbletea007.ji.session.SessionStore;
import io.github.bubbletea007.ji.workspace.CommandRunner;
import io.github.bubbletea007.ji.workspace.JsonlSessionStore;
import io.github.bubbletea007.ji.workspace.SandboxPolicy;
import io.github.bubbletea007.ji.workspace.Workspace;

/** Auto-configures the optional {@code ji-workspace} {@link Workspace} and {@link JsonlSessionStore} beans. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = "io.github.bubbletea007.ji.workspace.Workspace")
@EnableConfigurationProperties(JiProperties.class)
public class JiWorkspaceAutoConfiguration {

    @Bean
    @Conditional(JiConditions.OnWorkspacePath.class)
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
        Path path;
        try {
            path = Path.of(ws.path().trim());
        } catch (InvalidPathException e) {
            throw new JiConfigurationException(
                    "Invalid ji.workspace.path '" + ws.path() + "': " + e.getMessage(),
                    "Set ji.workspace.path to a valid filesystem directory path.");
        }
        SandboxPolicy policy = sandboxPolicy.getIfAvailable();
        if (policy == null) {
            policy = SandboxPolicy.host().withEnvironment(ws.inheritFullBashEnv(), ws.bashEnvAllowlist());
        }
        Workspace workspace = Workspace.of(path)
                .withTools(mode)
                .withConfine(ws.confine())
                .withLoadResources(ws.loadResources())
                .withSandboxPolicy(policy);
        CommandRunner runner = commandRunner.getIfAvailable();
        if (runner != null) workspace = workspace.withCommandRunner(runner);
        return workspace;
    }

    @Bean
    @Conditional(JiConditions.OnWorkspaceOrSessionDir.class)
    @ConditionalOnMissingBean(SessionStore.class)
    SessionStore jiJsonlSessionStore(JiProperties properties) {
        String configuredDir = properties.session().dir();
        Path targetDir;
        try {
            if (configuredDir != null && !configuredDir.isBlank()) {
                targetDir = Path.of(configuredDir.trim()).toAbsolutePath().normalize();
            } else {
                targetDir = Path.of(properties.workspace().path().trim())
                        .toAbsolutePath()
                        .normalize()
                        .resolve(".ji/sessions");
            }
        } catch (InvalidPathException e) {
            throw new JiConfigurationException(
                    "Invalid session store directory path: " + e.getMessage(),
                    "Set ji.session.dir (or ji.workspace.path) to a valid filesystem path.");
        }
        return new JsonlSessionStore(targetDir, properties.session().fsync());
    }
}
