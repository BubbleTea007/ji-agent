package io.github.bubbletea007.ji.spring;

import io.github.bubbletea007.ji.ai.Models;

/**
 * Callback interface implemented by Spring beans to customize each auto-configured
 * {@link Models.Builder} (for example, to attach custom {@link java.net.http.HttpClient}s or
 * default {@link io.github.bubbletea007.ji.ai.ChatOptions}) before the {@link io.github.bubbletea007.ji.ai.ChatModel}
 * bean is built.
 */
@FunctionalInterface
public interface ModelsBuilderCustomizer {
    void customize(String modelName, Models.Builder builder);
}
