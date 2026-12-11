package io.github.bubbletea007.ji.ai;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry mapping {@code provider/modelId} keys (and optional aliases) to
 * {@link ChatModel} instances for dynamic model lookup, routing, and session model restoration.
 */
public final class ModelRegistry {
    private final ConcurrentHashMap<String, ChatModel> models = new ConcurrentHashMap<>();

    public ModelRegistry() {}

    public static ModelRegistry of(ChatModel... initial) {
        ModelRegistry registry = new ModelRegistry();
        if (initial != null) {
            for (ChatModel model : initial) registry.register(model);
        }
        return registry;
    }

    public static ModelRegistry of(Collection<? extends ChatModel> initial) {
        ModelRegistry registry = new ModelRegistry();
        if (initial != null) initial.forEach(registry::register);
        return registry;
    }

    /**
     * Registers a model under its canonical {@code provider/id} key, failing fast if a different
     * {@link ChatModel} instance is already registered under that key (use {@link #replace(ChatModel)}
     * to overwrite intentionally).
     */
    public ModelRegistry register(ChatModel model) {
        Objects.requireNonNull(model, "model");
        String key = canonicalKey(model.info().provider(), model.info().id());
        ChatModel existing = models.putIfAbsent(key, model);
        if (existing != null && existing != model) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "Duplicate model key '" + key + "' in ModelRegistry; assign a distinct provider or use replace()");
        }
        return this;
    }

    /** Registers or replaces a model under its canonical {@code provider/id} key. */
    public ModelRegistry replace(ChatModel model) {
        Objects.requireNonNull(model, "model");
        models.put(canonicalKey(model.info().provider(), model.info().id()), model);
        return this;
    }

    /** Registers a model under a custom alias (in addition to its canonical key if desired). */
    public ModelRegistry register(String alias, ChatModel model) {
        Objects.requireNonNull(alias, "alias");
        Objects.requireNonNull(model, "model");
        if (alias.isBlank()) throw new IllegalArgumentException("alias must not be blank");
        models.put(alias.trim(), model);
        return this;
    }

    public boolean unregister(String provider, String modelId) {
        return models.remove(canonicalKey(provider, modelId)) != null;
    }

    public boolean unregister(String alias) {
        return alias != null && models.remove(alias.trim()) != null;
    }

    public Optional<ChatModel> find(String provider, String modelId) {
        if (provider == null || modelId == null) return Optional.empty();
        return Optional.ofNullable(models.get(canonicalKey(provider, modelId)));
    }

    public Optional<ChatModel> find(String keyOrAlias) {
        if (keyOrAlias == null || keyOrAlias.isBlank()) return Optional.empty();
        return Optional.ofNullable(models.get(keyOrAlias.trim()));
    }

    public ChatModel resolve(String provider, String modelId) {
        return find(provider, modelId)
                .orElseThrow(() -> new JiException(
                        JiException.Code.INVALID_CONFIG, "Model not registered: " + canonicalKey(provider, modelId)));
    }

    public ChatModel resolve(String keyOrAlias) {
        return find(keyOrAlias)
                .orElseThrow(
                        () -> new JiException(JiException.Code.INVALID_CONFIG, "Model not registered: " + keyOrAlias));
    }

    public List<ChatModel> list() {
        return List.copyOf(new LinkedHashSet<>(models.values()));
    }

    public static String canonicalKey(String provider, String modelId) {
        return Objects.requireNonNull(provider, "provider") + "/" + Objects.requireNonNull(modelId, "modelId");
    }
}
