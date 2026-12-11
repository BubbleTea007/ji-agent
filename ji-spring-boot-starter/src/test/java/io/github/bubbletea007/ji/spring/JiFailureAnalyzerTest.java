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
        JiConfigurationException cause = new JiConfigurationException(
                "ji.workspace.path", "io.github.bubbletea007:ji-agent", "Add ji-agent to the classpath.");
        FailureAnalysis analysis =
                new JiFailureAnalyzer().analyze(new BeanCreationException("missing dependency", cause));
        assertThat(analysis).isNotNull();
        assertThat(analysis.getDescription()).contains("ji.workspace.path", "ji-agent");
        assertThat(analysis.getAction()).contains("Add ji-agent to the classpath.");
        assertThat(analysis.getCause()).isSameAs(cause);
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
