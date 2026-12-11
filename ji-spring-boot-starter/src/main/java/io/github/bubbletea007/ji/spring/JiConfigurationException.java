package io.github.bubbletea007.ji.spring;

import java.util.Objects;

/** Actionable configuration failure surfaced through a Spring Boot {@code FailureAnalyzer}. */
public final class JiConfigurationException extends RuntimeException {

    private final String feature;
    private final String artifact;
    private final String hint;

    public JiConfigurationException(String feature, String artifact, String hint) {
        super("Configured " + Objects.requireNonNull(feature, "feature") + " requires "
                + Objects.requireNonNull(artifact, "artifact") + ". " + Objects.requireNonNull(hint, "hint"));
        this.feature = feature;
        this.artifact = artifact;
        this.hint = hint;
    }

    public String feature() {
        return feature;
    }

    public String artifact() {
        return artifact;
    }

    public String hint() {
        return hint;
    }
}
