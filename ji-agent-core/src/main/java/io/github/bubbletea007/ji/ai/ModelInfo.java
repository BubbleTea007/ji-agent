package io.github.bubbletea007.ji.ai;

import java.util.Objects;

/** Lightweight immutable descriptor of a chat model. */
public record ModelInfo(String provider, String id, int contextWindow, boolean reasoning) {

    public static final int DEFAULT_CONTEXT_WINDOW = 128_000;

    public ModelInfo {
        provider = Objects.requireNonNull(provider, "provider");
        id = Objects.requireNonNull(id, "id");
        contextWindow = contextWindow <= 0 ? DEFAULT_CONTEXT_WINDOW : contextWindow;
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
}
