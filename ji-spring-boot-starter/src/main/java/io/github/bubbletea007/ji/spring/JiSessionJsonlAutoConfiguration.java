package io.github.bubbletea007.ji.spring;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import io.github.bubbletea007.ji.session.SessionStore;
import io.github.bubbletea007.ji.session.jsonl.JsonlSessionStore;

/** Auto-configures the optional {@code ji-session-jsonl} local file {@link SessionStore} bean. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = "io.github.bubbletea007.ji.session.jsonl.JsonlSessionStore")
@EnableConfigurationProperties(JiProperties.class)
public class JiSessionJsonlAutoConfiguration {

    @Bean
    @Conditional(JiAutoConfiguration.OnWorkspaceOrSessionDirCondition.class)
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
