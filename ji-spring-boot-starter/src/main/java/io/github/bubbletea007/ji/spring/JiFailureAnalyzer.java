package io.github.bubbletea007.ji.spring;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** Renders missing optional {@code ji-agent} / MCP dependencies as a standard Boot diagnosis. */
public final class JiFailureAnalyzer extends AbstractFailureAnalyzer<JiConfigurationException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, JiConfigurationException cause) {
        String description = "Configured " + cause.feature() + " requires " + cause.artifact() + ".";
        String action =
                cause.hint() + " Add the dependency, remove the property, or provide the corresponding custom bean.";
        return new FailureAnalysis(description, action, cause);
    }
}
