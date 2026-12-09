package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Unified factory for pure JDK 21 HTTP/2 SSE {@link ChatModel}s (OpenAI, OpenAI-compatible
 * dialects, Anthropic, and Google Gemini).
 */
public final class Models {
    public static final String OPENAI_BASE_URL = "https://api.openai.com/v1";
    public static final String ANTHROPIC_BASE_URL = "https://api.anthropic.com";
    public static final String ANTHROPIC_VERSION = "2023-06-01";
    public static final int ANTHROPIC_DEFAULT_MAX_TOKENS = 8_192;
    public static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    private Models() {}

    public enum ApiMode {
        CHAT_COMPLETIONS,
        RESPONSES
    }

    public record Dialect(
            String maxTokensField,
            boolean supportsDeveloperRole,
            boolean supportsStore,
            boolean supportsUsageInStreaming,
            boolean supportsStrictTools,
            boolean requiresReasoningContentOnAssistant,
            boolean requiresToolResultName,
            ThinkingFormat thinkingFormat,
            StructuredOutputMode structuredOutputMode,
            Map<String, Object> extraBody) {

        public enum ThinkingFormat {
            OPENAI,
            DEEPSEEK,
            OPENROUTER,
            NONE
        }

        public enum StructuredOutputMode {
            JSON_SCHEMA,
            JSON_OBJECT,
            NONE
        }

        public static final Dialect STANDARD = new Dialect(
                "max_completion_tokens",
                true,
                true,
                true,
                true,
                false,
                false,
                ThinkingFormat.OPENAI,
                StructuredOutputMode.JSON_SCHEMA,
                Map.of());
        public static final Dialect COMPATIBLE = new Dialect(
                "max_tokens",
                false,
                false,
                true,
                false,
                false,
                false,
                ThinkingFormat.NONE,
                StructuredOutputMode.JSON_OBJECT,
                Map.of());
        public static final Dialect DEEPSEEK = new Dialect(
                "max_tokens",
                false,
                false,
                true,
                false,
                true,
                false,
                ThinkingFormat.DEEPSEEK,
                StructuredOutputMode.JSON_OBJECT,
                Map.of());
        public static final Dialect OPENROUTER = new Dialect(
                "max_tokens",
                false,
                false,
                true,
                false,
                false,
                false,
                ThinkingFormat.OPENROUTER,
                StructuredOutputMode.JSON_SCHEMA,
                Map.of());

        public Dialect {
            maxTokensField =
                    maxTokensField == null || maxTokensField.isBlank() ? "max_completion_tokens" : maxTokensField;
            thinkingFormat = thinkingFormat == null ? ThinkingFormat.NONE : thinkingFormat;
            structuredOutputMode =
                    structuredOutputMode == null ? StructuredOutputMode.JSON_OBJECT : structuredOutputMode;
            extraBody = extraBody == null ? Map.of() : Map.copyOf(extraBody);
        }
    }

    /** Creates an OpenAI (Chat Completions or Responses) model builder. */
    public static OpenAiBuilder openai(String model) {
        return new OpenAiBuilder().model(model);
    }

    /**
     * Creates an OpenAI-compatible model builder pre-configured with {@code baseUrl}, provider
     * {@code "openai-compatible"}, and {@link Dialect#COMPATIBLE}. Never falls back to
     * {@code OPENAI_API_KEY} for non-OpenAI hosts.
     */
    public static OpenAiBuilder compatible(String baseUrl, String model) {
        return new OpenAiBuilder()
                .provider("openai-compatible")
                .baseUrl(Objects.requireNonNull(baseUrl, "baseUrl"))
                .model(model)
                .dialect(Dialect.COMPATIBLE);
    }

    /** Creates an Anthropic Messages API model builder. */
    public static AnthropicBuilder anthropic(String model) {
        return new AnthropicBuilder().model(model);
    }

    /** Creates a native Google Gemini REST streaming model builder. */
    public static GeminiBuilder gemini(String model) {
        return new GeminiBuilder().model(model);
    }

    /** Shared sealed builder for HTTP-backed {@link ChatModel}s. */
    public abstract static sealed class Builder<B extends Builder<B>>
            permits OpenAiBuilder, AnthropicBuilder, GeminiBuilder {
        String provider;
        protected String model;
        protected String baseUrl;
        protected String apiKey;
        protected Supplier<String> apiKeySupplier;
        protected final Map<String, String> headers = new LinkedHashMap<>();
        protected Duration timeout;
        protected String httpProxy;
        protected Integer defaultMaxTokens;
        protected int contextWindow = ModelInfo.DEFAULT_CONTEXT_WINDOW;
        protected boolean reasoning;
        protected final List<ProviderHook> hooks = new ArrayList<>();
        protected ModelInfo modelInfo;

        protected Builder(String provider, String baseUrl) {
            this.provider = provider;
            this.baseUrl = baseUrl;
        }

        protected abstract B self();

        public B provider(String value) {
            provider = value;
            return self();
        }

        public B model(String value) {
            model = Objects.requireNonNull(value, "model");
            return self();
        }

        public B baseUrl(String value) {
            baseUrl = value;
            return self();
        }

        public B apiKey(String value) {
            apiKey = value;
            return self();
        }

        public B apiKeySupplier(Supplier<String> value) {
            apiKeySupplier = value;
            return self();
        }

        public B header(String key, String value) {
            if (key != null && value != null) headers.put(key, value);
            return self();
        }

        public B timeout(Duration value) {
            timeout = value;
            return self();
        }

        public B httpProxy(String value) {
            httpProxy = value;
            return self();
        }

        public B defaultMaxTokens(int value) {
            defaultMaxTokens = value > 0 ? value : null;
            return self();
        }

        public B hook(ProviderHook hook) {
            hooks.add(Objects.requireNonNull(hook, "hook"));
            return self();
        }

        public B hooks(Collection<? extends ProviderHook> values) {
            if (values != null) values.forEach(this::hook);
            return self();
        }

        public B modelInfo(ModelInfo value) {
            modelInfo = value;
            return self();
        }

        public B contextWindow(int value) {
            contextWindow = value;
            return self();
        }

        public B reasoning(boolean value) {
            reasoning = value;
            return self();
        }

        public abstract ChatModel build();

        HttpChatModel.Config buildConfig(String defaultProvider, String defaultBaseUrl) {
            if (modelInfo == null && (model == null || model.isBlank())) {
                throw new IllegalArgumentException(defaultProvider + " model id is required");
            }
            String p = (provider == null || provider.isBlank()) ? defaultProvider : provider;
            ModelInfo info = modelInfo != null ? modelInfo : new ModelInfo(p, model, contextWindow, reasoning);
            String url = (baseUrl == null || baseUrl.isBlank()) ? defaultBaseUrl : baseUrl;
            final String fixedKey = apiKey;
            Supplier<String> keySup = apiKeySupplier != null ? apiKeySupplier : () -> fixedKey;
            return new HttpChatModel.Config(info, url, headers, timeout, httpProxy, defaultMaxTokens, keySup, hooks);
        }
    }

    public static final class OpenAiBuilder extends Builder<OpenAiBuilder> {
        private ApiMode apiMode = ApiMode.CHAT_COMPLETIONS;
        private Dialect dialect;

        private OpenAiBuilder() {
            super("openai", OPENAI_BASE_URL);
        }

        @Override
        protected OpenAiBuilder self() {
            return this;
        }

        public OpenAiBuilder apiMode(ApiMode value) {
            apiMode = Objects.requireNonNull(value, "apiMode");
            return this;
        }

        public OpenAiBuilder dialect(Dialect value) {
            dialect = Objects.requireNonNull(value, "dialect");
            return this;
        }

        @Override
        public ChatModel build() {
            HttpChatModel.Config cfg = buildConfig("openai", OPENAI_BASE_URL);
            boolean official = isOfficialOpenAiHost(cfg.baseUrl());
            Dialect resolved = dialect != null ? dialect : (official ? Dialect.STANDARD : Dialect.COMPATIBLE);
            HttpChatModel.Protocol protocol = apiMode == ApiMode.RESPONSES
                    ? OpenAiProtocols.responses(cfg.info(), resolved)
                    : OpenAiProtocols.chatCompletions(cfg.info(), resolved);
            return new HttpChatModel(
                    cfg,
                    new HttpChatModel.Auth(
                            official ? "OPENAI_API_KEY" : "", "Authorization", "Bearer ", Map.of(), official),
                    protocol);
        }

        private static boolean isOfficialOpenAiHost(String u) {
            try {
                return "api.openai.com".equalsIgnoreCase(URI.create(u).getHost());
            } catch (Exception e) {
                return false;
            }
        }
    }

    public static final class AnthropicBuilder extends Builder<AnthropicBuilder> {
        private boolean cacheControl = true;

        private AnthropicBuilder() {
            super("anthropic", ANTHROPIC_BASE_URL);
            contextWindow = 200_000;
            defaultMaxTokens = ANTHROPIC_DEFAULT_MAX_TOKENS;
            reasoning = true;
        }

        @Override
        protected AnthropicBuilder self() {
            return this;
        }

        public AnthropicBuilder cacheControl(boolean value) {
            cacheControl = value;
            return this;
        }

        @Override
        public ChatModel build() {
            HttpChatModel.Config cfg = buildConfig("anthropic", ANTHROPIC_BASE_URL);
            boolean official = isOfficialAnthropicHost(cfg.baseUrl());
            return new HttpChatModel(
                    cfg,
                    new HttpChatModel.Auth(
                            official ? "ANTHROPIC_API_KEY" : "",
                            "x-api-key",
                            "",
                            Map.of("anthropic-version", ANTHROPIC_VERSION),
                            official),
                    new AnthropicProtocol(cfg.info(), cacheControl));
        }

        private static boolean isOfficialAnthropicHost(String u) {
            try {
                return "api.anthropic.com".equalsIgnoreCase(URI.create(u).getHost());
            } catch (Exception e) {
                return false;
            }
        }
    }

    public static final class GeminiBuilder extends Builder<GeminiBuilder> {
        private GeminiBuilder() {
            super("gemini", GEMINI_BASE_URL);
            contextWindow = 1_048_576;
            reasoning = true;
        }

        @Override
        protected GeminiBuilder self() {
            return this;
        }

        @Override
        public ChatModel build() {
            HttpChatModel.Config cfg = buildConfig("gemini", GEMINI_BASE_URL);
            boolean official = isOfficialGeminiHost(cfg.baseUrl());
            return new HttpChatModel(
                    cfg,
                    new HttpChatModel.Auth(official ? "GEMINI_API_KEY" : "", "x-goog-api-key", "", Map.of(), official),
                    new GeminiProtocol(cfg.info()));
        }

        private static boolean isOfficialGeminiHost(String u) {
            try {
                return "generativelanguage.googleapis.com"
                        .equalsIgnoreCase(URI.create(u).getHost());
            } catch (Exception e) {
                return false;
            }
        }
    }
}
