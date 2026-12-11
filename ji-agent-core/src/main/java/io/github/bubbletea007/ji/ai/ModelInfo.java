package io.github.bubbletea007.ji.ai;

import java.util.Objects;

/** Lightweight immutable descriptor of a chat model. */
public final class ModelInfo {

    public static final int DEFAULT_CONTEXT_WINDOW = 128_000;

    private final String provider;
    private final String id;
    private final int contextWindow;
    private final boolean reasoning;

    public ModelInfo(String provider, String id, int contextWindow, boolean reasoning) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.id = Objects.requireNonNull(id, "id");
        this.contextWindow = contextWindow <= 0 ? DEFAULT_CONTEXT_WINDOW : contextWindow;
        this.reasoning = reasoning;
    }

    public String provider() {
        return provider;
    }

    public String id() {
        return id;
    }

    public int contextWindow() {
        return contextWindow;
    }

    public boolean reasoning() {
        return reasoning;
    }

    public static ModelInfo of(String provider, String id) {
        return new ModelInfo(provider, id, DEFAULT_CONTEXT_WINDOW, false);
    }

    public ModelInfo withContextWindow(int value) {
        return new ModelInfo(provider, id, value, reasoning);
    }

    public ModelInfo withReasoning(boolean value) {
        return new ModelInfo(provider, id, contextWindow, value);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ModelInfo other)) return false;
        return contextWindow == other.contextWindow
                && reasoning == other.reasoning
                && Objects.equals(provider, other.provider)
                && Objects.equals(id, other.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(provider, id, contextWindow, reasoning);
    }

    @Override
    public String toString() {
        return "ModelInfo[provider=" + provider + ", id=" + id + ", contextWindow=" + contextWindow + ", reasoning="
                + reasoning + "]";
    }
}
