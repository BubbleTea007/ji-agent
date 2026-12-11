package io.github.bubbletea007.ji.spring;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** Renders {@link JiConfigurationException} as a standard Spring Boot startup diagnosis. */
public final class JiFailureAnalyzer extends AbstractFailureAnalyzer<JiConfigurationException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, JiConfigurationException cause) {
        return new FailureAnalysis(cause.description(), cause.action(), cause);
    }
}
