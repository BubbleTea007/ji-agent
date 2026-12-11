package io.github.bubbletea007.ji.spring;

import java.util.Objects;

/** Actionable configuration failure surfaced through {@link JiFailureAnalyzer}. */
public final class JiConfigurationException extends RuntimeException {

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
        String act = Objects.requireNonNull(hint, "hint")
                + " Add the dependency, remove the property, or provide the corresponding custom bean.";
        return new JiConfigurationException(desc, act);
    }

    public String description() {
        return description;
    }

    public String action() {
        return action;
    }
}
