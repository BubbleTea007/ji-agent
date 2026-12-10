package io.github.bubbletea007.ji.ai;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Reasoning/thinking effort level requested from a chat model. */
public enum ThinkingLevel {
    OFF("off"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max");

    private final String json;

    ThinkingLevel(String json) {
        this.json = json;
    }

    @JsonValue
    public String json() {
        return json;
    }

    public boolean isEnabled() {
        return this != OFF;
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
