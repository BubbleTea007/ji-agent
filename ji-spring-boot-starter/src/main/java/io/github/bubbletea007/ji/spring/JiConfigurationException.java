package io.github.bubbletea007.ji.spring;

import java.util.Objects;

/** Actionable configuration failure surfaced through {@link JiFailureAnalyzer}. */
public final class JiConfigurationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String description;
    private final String action;

    public JiConfigurationException(String description, String action) {
        super(Objects.requireNonNull(description, "description") + " " + Objects.requireNonNull(action, "action"));
        this.description = description;
        this.action = action;
    }

    public static JiConfigurationException missingDependency(String feature, String artifact, String hint) {
        String desc = "Configured " + Objects.requireNonNull(feature, "feature") + " requires "
                + Objects.requireNonNull(artifact, "artifact") + ".";
        return new JiConfigurationException(desc, Objects.requireNonNull(hint, "hint"));
    }

    public String description() {
        return description;
    }

    public String action() {
        return action;
    }
}
