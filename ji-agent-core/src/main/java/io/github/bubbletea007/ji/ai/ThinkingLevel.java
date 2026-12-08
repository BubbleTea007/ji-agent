package io.github.bubbletea007.ji.ai;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Reasoning/thinking effort level requested from a chat model. */
public enum ThinkingLevel {
    OFF("off", 0),
    MINIMAL("minimal", 1_024),
    LOW("low", 2_048),
    MEDIUM("medium", 8_192),
    HIGH("high", 16_384),
    XHIGH("xhigh", 32_768),
    MAX("max", 65_536);

    private final String json;
    private final int defaultBudgetTokens;

    ThinkingLevel(String json, int defaultBudgetTokens) {
        this.json = json;
        this.defaultBudgetTokens = defaultBudgetTokens;
    }

    @JsonValue
    public String json() {
        return json;
    }

    public boolean isEnabled() {
        return this != OFF;
    }

    public int defaultBudgetTokens() {
        return defaultBudgetTokens;
    }

    @JsonCreator
    public static ThinkingLevel from(String value) {
        if (value == null || value.isBlank()) return OFF;
        String norm = value.trim().toLowerCase(Locale.ROOT);
        for (ThinkingLevel level : values()) {
            if (level.json.equals(norm) || level.name().equalsIgnoreCase(norm)) return level;
        }
        throw new IllegalArgumentException("Unknown thinking level: " + value);
    }
}
