package io.github.bubbletea007.ji.spring;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.diagnostics.FailureAnalysis;

import static org.assertj.core.api.Assertions.assertThat;

class JiFailureAnalyzerTest {

    @Test
    void rendersActionableFailureAnalysis() {
        JiConfigurationException missingDep = JiConfigurationException.missingDependency(
                "ji.workspace.path", "io.github.bubbletea007:ji-agent", "Add ji-agent to the classpath.");
        FailureAnalysis depAnalysis =
                new JiFailureAnalyzer().analyze(new BeanCreationException("missing dependency", missingDep));
        assertThat(depAnalysis).isNotNull();
        assertThat(depAnalysis.getDescription()).contains("ji.workspace.path", "ji-agent");
        assertThat(depAnalysis.getAction()).contains("Add ji-agent to the classpath.");
        assertThat(depAnalysis.getCause()).isSameAs(missingDep);

        JiConfigurationException configError = new JiConfigurationException(
                "Multiple ChatModel beans found.", "Set ji.agent.model or mark one model primary.");
        FailureAnalysis configAnalysis =
                new JiFailureAnalyzer().analyze(new BeanCreationException("invalid config", configError));
        assertThat(configAnalysis).isNotNull();
        assertThat(configAnalysis.getDescription()).isEqualTo("Multiple ChatModel beans found.");
        assertThat(configAnalysis.getAction()).isEqualTo("Set ji.agent.model or mark one model primary.");
        assertThat(configAnalysis.getCause()).isSameAs(configError);
    }

    @Test
    void isRegisteredAsSpringBootFailureAnalyzer() throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("META-INF/spring.factories")) {
            assertThat(in).isNotNull();
            String factories = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(factories)
                    .contains("org.springframework.boot.diagnostics.FailureAnalyzer")
                    .contains("io.github.bubbletea007.ji.spring.JiFailureAnalyzer");
        }
    }
}
