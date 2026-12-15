package io.github.bubbletea007.ji.spring;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.BeanRegistrar;
import org.springframework.beans.factory.BeanRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.HttpInterceptor;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.Timeouts;

/**
 * Registers named {@link ChatModel} beans from {@code ji.models.<name>.*}.
 *
 * <p>Kept separate from {@link JiAutoConfiguration} so the registrar runs before any
 * {@code @ConditionalOnBean(ChatModel.class)} bean methods. User-declared beans with the same name
 * take precedence over auto-registered entries.
 */
@AutoConfiguration(before = JiAutoConfiguration.class)
@EnableConfigurationProperties(JiProperties.class)
@Import(JiModelsAutoConfiguration.ModelsRegistrar.class)
public class JiModelsAutoConfiguration {

    static final class ModelsRegistrar implements BeanRegistrar {

        @Override
        public void register(BeanRegistry registry, Environment environment) {
            Map<String, JiProperties.ModelProps> configured = Binder.get(environment)
                    .bind("ji.models", Bindable.mapOf(String.class, JiProperties.ModelProps.class))
                    .orElse(Map.of());
            List<String> primaries = new ArrayList<>();
            configured.forEach((name, props) -> {
                if (registry.containsBean(name)) return;
                if (props == null || props.model() == null || props.model().isBlank()) {
                    throw new JiConfigurationException(
                            "Configured ji.models." + name + ".model is required and must not be blank.",
                            "Set ji.models." + name + ".model to a valid provider model identifier.");
                }
                if (props.primary()) primaries.add(name);
            });
            if (primaries.size() > 1) {
                throw new JiConfigurationException(
                        "Multiple ji.models.* entries are marked primary=true: " + String.join(", ", primaries) + ".",
                        "Set primary=true on at most one ji.models.<name> entry, or select via ji.agent.model.");
            }
            configured.forEach((name, props) -> {
                if (registry.containsBean(name)) return;
                registry.registerBean(name, ChatModel.class, spec -> {
                    if (props.primary()) spec.primary();
                    spec.supplier(ctx -> createModel(
                            ctx.bean(JiProperties.class),
                            name,
                            ctx.beanProvider(HttpInterceptor.class),
                            ctx.beanProvider(ModelsBuilderCustomizer.class)));
                });
            });
        }
    }

    private static ChatModel createModel(
            JiProperties properties,
            String modelName,
            ObjectProvider<HttpInterceptor> interceptors,
            ObjectProvider<ModelsBuilderCustomizer> customizers) {
        JiProperties.ModelProps props = properties.models().get(modelName);
        if (props == null) {
            throw new JiConfigurationException(
                    "Configured model properties not found for ji.models." + modelName + ".",
                    "Ensure ji.models." + modelName + " remains bound in the Spring Environment.");
        }
        try {
            return buildModel(props, modelName, interceptors, customizers);
        } catch (JiConfigurationException e) {
            throw e;
        } catch (JiException | IllegalArgumentException e) {
            throw new JiConfigurationException(
                    "Invalid configuration for ji.models." + modelName + ": " + e.getMessage(),
                    "Review ji.models." + modelName + ".* properties (type, model, api-mode, base-url, http-proxy).");
        }
    }

    private static ChatModel buildModel(
            JiProperties.ModelProps props,
            String beanName,
            ObjectProvider<HttpInterceptor> interceptors,
            ObjectProvider<ModelsBuilderCustomizer> customizers) {
        Models.Builder builder = switch (props.type()) {
            case ANTHROPIC -> Models.anthropic(props.model());
            case GEMINI -> Models.gemini(props.model());
            case OPENAI -> {
                Models.Builder oai = Models.openai(props.model());
                if (props.apiMode() != null) oai.apiMode(props.apiMode());
                yield oai;
            }
        };
        builder.interceptors(interceptors.orderedStream().toList());
        if (!props.headers().isEmpty()) builder.headers(props.headers());
        if (!props.extraBody().isEmpty()) builder.extraBody(props.extraBody());
        if (props.provider() != null && !props.provider().isBlank()) {
            builder.provider(props.provider());
        } else if (props.baseUrl() != null && !props.baseUrl().isBlank() && beanName != null && !beanName.isBlank()) {
            builder.provider(beanName);
        }
        if (props.apiKey() != null && !props.apiKey().isBlank()) builder.apiKey(props.apiKey());
        if (props.baseUrl() != null && !props.baseUrl().isBlank()) builder.baseUrl(props.baseUrl());
        if (props.defaultMaxTokens() != null) builder.defaultMaxTokens(props.defaultMaxTokens());
        if (props.contextWindow() != null) builder.contextWindow(props.contextWindow());
        if (props.reasoning() != null) builder.reasoning(props.reasoning());
        if (props.ttfbTimeout() != null || props.idleTimeout() != null || props.totalTimeout() != null) {
            Timeouts timeouts = Timeouts.defaults();
            if (props.ttfbTimeout() != null) timeouts = timeouts.withTtfb(props.ttfbTimeout());
            if (props.idleTimeout() != null) timeouts = timeouts.withIdle(props.idleTimeout());
            if (props.totalTimeout() != null) timeouts = timeouts.withTotal(props.totalTimeout());
            builder.timeouts(timeouts);
        }
        if (props.maxSseFrameBytes() != null) {
            builder.maxSseFrameBytes(Math.toIntExact(props.maxSseFrameBytes().toBytes()));
        }
        if (props.httpProxy() != null && !props.httpProxy().isBlank()) builder.httpProxy(props.httpProxy());
        customizers.orderedStream().forEach(c -> c.customize(beanName, builder));
        ChatModel built = builder.build();
        if (props.maxRetries() <= 0) return built;
        return built.withRetry(props.maxRetries());
    }
}
