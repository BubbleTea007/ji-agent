package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Unified factory for pure JDK 21 HTTP/2 SSE {@link ChatModel}s (OpenAI, OpenAI-compatible Chat
 * Completions, Anthropic, and Google Gemini).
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

    private enum Wire {
        OPENAI("openai", OPENAI_BASE_URL, "api.openai.com", ModelInfo.DEFAULT_CONTEXT_WINDOW, false, null),
        ANTHROPIC("anthropic", ANTHROPIC_BASE_URL, "api.anthropic.com", 200_000, true, ANTHROPIC_DEFAULT_MAX_TOKENS),
        GEMINI("gemini", GEMINI_BASE_URL, "generativelanguage.googleapis.com", 1_048_576, true, null);

        final String defaultProvider;
        final String defaultBaseUrl;
        final String officialHost;
        final int defaultContextWindow;
        final boolean defaultReasoning;
        final Integer defaultMaxTokens;

        Wire(
                String defaultProvider,
                String defaultBaseUrl,
                String officialHost,
                int defaultContextWindow,
                boolean defaultReasoning,
                Integer defaultMaxTokens) {
            this.defaultProvider = defaultProvider;
            this.defaultBaseUrl = defaultBaseUrl;
            this.officialHost = officialHost;
            this.defaultContextWindow = defaultContextWindow;
            this.defaultReasoning = defaultReasoning;
            this.defaultMaxTokens = defaultMaxTokens;
        }
    }

    /** Creates an OpenAI model builder (defaults to Responses API on the official host). */
    public static Builder openai(String model) {
        return new Builder(Wire.OPENAI).model(model);
    }

    /** Creates an OpenAI Responses API ({@code /responses}) model builder. */
    public static Builder openaiResponses(String model) {
        return new Builder(Wire.OPENAI).model(model).apiMode(ApiMode.RESPONSES);
    }

    /** Creates an OpenAI Chat Completions ({@code /chat/completions}) model builder. */
    public static Builder openaiChat(String model) {
        return new Builder(Wire.OPENAI).model(model).apiMode(ApiMode.CHAT_COMPLETIONS);
    }

    /**
     * Creates an OpenAI-compatible Chat Completions model builder with an explicit logical
     * {@code provider} identifier (used as the {@link ModelRegistry} and session persistence
     * namespace), custom {@code baseUrl}, and {@code model}. Never falls back to
     * {@code OPENAI_API_KEY} for non-OpenAI hosts.
     */
    public static Builder compatible(String provider, String baseUrl, String model) {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException(
                    "provider must be non-blank for OpenAI-compatible models (e.g. \"deepseek\", \"ollama\")");
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must be non-blank for OpenAI-compatible models");
        }
        return new Builder(Wire.OPENAI)
                .provider(provider.trim())
                .baseUrl(baseUrl)
                .model(model)
                .apiMode(ApiMode.CHAT_COMPLETIONS);
    }

    /** Creates an Anthropic Messages API model builder. */
    public static Builder anthropic(String model) {
        return new Builder(Wire.ANTHROPIC).model(model);
    }

    /** Creates a native Google Gemini REST streaming model builder. */
    public static Builder gemini(String model) {
        return new Builder(Wire.GEMINI).model(model);
    }

    /** Single unified fluent builder for all HTTP-backed {@link ChatModel}s. */
    public static final class Builder {
        private final Wire wire;
        private String provider;
        private String model;
        private String baseUrl;
        private Supplier<String> apiKeySupplier;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final Map<String, Object> extraBody = new LinkedHashMap<>();
        private Timeouts timeouts = Timeouts.defaults();
        private int maxSseFrameBytes = HttpChatModel.DEFAULT_MAX_SSE_FRAME_BYTES;
        private String httpProxy;
        private HttpClient httpClient;
        private Integer defaultMaxTokens;
        private boolean defaultMaxTokensSet;
        private ChatOptions defaultOptions;
        private int contextWindow;
        private boolean reasoning;
        private ApiMode apiMode;
        private final List<HttpInterceptor> interceptors = new ArrayList<>();

        private Builder(Wire wire) {
            this.wire = wire;
            this.provider = wire.defaultProvider;
            this.baseUrl = wire.defaultBaseUrl;
            this.contextWindow = wire.defaultContextWindow;
            this.reasoning = wire.defaultReasoning;
            this.defaultMaxTokens = wire.defaultMaxTokens;
        }

        public Builder provider(String value) {
            provider = value;
            return this;
        }

        public Builder model(String value) {
            model = Objects.requireNonNull(value, "model");
            return this;
        }

        public Builder baseUrl(String value) {
            baseUrl = value;
            return this;
        }

        public Builder apiKey(String value) {
            return apiKeySupplier(value == null ? null : () -> value);
        }

        public Builder apiKeySupplier(Supplier<String> value) {
            apiKeySupplier = value;
            return this;
        }

        public Builder header(String key, String value) {
            if (key != null && value != null) headers.put(key, value);
            return this;
        }

        public Builder headers(Map<String, String> values) {
            if (values != null) values.forEach(this::header);
            return this;
        }

        public Builder extraBody(String key, Object value) {
            if (key != null) {
                if (value == null) extraBody.remove(key);
                else extraBody.put(key, value);
            }
            return this;
        }

        public Builder extraBody(Map<String, Object> values) {
            if (values != null) values.forEach(this::extraBody);
            return this;
        }

        /**
         * Sets the three-stage HTTP/SSE timeout configuration ({@code ttfb}, {@code idle}, and
         * optional {@code total}). Defaults to {@link Timeouts#defaults()}.
         */
        public Builder timeouts(Timeouts value) {
            timeouts = value == null ? Timeouts.defaults() : value;
            return this;
        }

        /** Sets the maximum buffered SSE frame/line size in bytes (defaults to 4 MiB). */
        public Builder maxSseFrameBytes(int value) {
            if (value < 1024) throw new IllegalArgumentException("maxSseFrameBytes must be >= 1024");
            maxSseFrameBytes = value;
            return this;
        }

        public Builder httpProxy(String value) {
            httpProxy = value;
            return this;
        }

        /**
         * Uses a caller-managed {@link HttpClient}; {@code ji-agent} never closes it. Mutually
         * exclusive with {@link #httpProxy(String)}. The client must use
         * {@link HttpClient.Redirect#NEVER} to prevent credentials from leaking across redirects.
         */
        public Builder httpClient(HttpClient value) {
            httpClient = value;
            return this;
        }

        public Builder defaultMaxTokens(int value) {
            defaultMaxTokens = value > 0 ? value : null;
            defaultMaxTokensSet = true;
            return this;
        }

        /** Sets default per-request {@link ChatOptions} merged beneath call-time options. */
        public Builder defaultOptions(ChatOptions value) {
            defaultOptions = value;
            defaultMaxTokensSet = false;
            return this;
        }

        public Builder apiMode(ApiMode value) {
            apiMode = Objects.requireNonNull(value, "apiMode");
            return this;
        }

        public Builder interceptor(HttpInterceptor interceptor) {
            interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder interceptors(Collection<? extends HttpInterceptor> values) {
            if (values != null) values.forEach(this::interceptor);
            return this;
        }

        public Builder contextWindow(int value) {
            contextWindow = value;
            return this;
        }

        public Builder reasoning(boolean value) {
            reasoning = value;
            return this;
        }

        public ChatModel build() {
            if (model == null || model.isBlank()) {
                throw new JiException(JiException.Code.INVALID_CONFIG, wire.defaultProvider + " model id is required");
            }
            if (apiMode != null && wire != Wire.OPENAI) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "apiMode is only supported for OpenAI models (provider wire: " + wire.defaultProvider + ")");
            }
            if (httpClient != null && httpProxy != null && !httpProxy.isBlank()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Cannot configure both httpClient and httpProxy; configure proxy on the custom HttpClient instead.");
            }
            String p = (provider == null || provider.isBlank()) ? wire.defaultProvider : provider;
            ModelInfo info = new ModelInfo(p, model, contextWindow, reasoning);
            String url = (baseUrl == null || baseUrl.isBlank()) ? wire.defaultBaseUrl : baseUrl;
            try {
                URI parsed = URI.create(url.trim());
                String scheme = parsed.getScheme();
                if (scheme == null
                        || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                        || parsed.getHost() == null) {
                    throw new JiException(
                            JiException.Code.INVALID_CONFIG,
                            "Invalid baseUrl (expected http/https URL with host): " + SecretRedactor.redactUrl(url));
                }
            } catch (IllegalArgumentException e) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "Invalid baseUrl: " + SecretRedactor.redactUrl(url), e);
            }
            Supplier<String> keySup = apiKeySupplier != null ? apiKeySupplier : () -> null;
            ChatOptions effectiveDefaults = defaultOptions != null ? defaultOptions : ChatOptions.defaults();
            if (defaultMaxTokensSet) {
                effectiveDefaults = effectiveDefaults.toBuilder()
                        .maxTokens(defaultMaxTokens)
                        .build();
            } else if (defaultMaxTokens != null && effectiveDefaults.maxTokens() == null) {
                effectiveDefaults = effectiveDefaults.toBuilder()
                        .maxTokens(defaultMaxTokens)
                        .build();
            }
            if (!extraBody.isEmpty()) {
                ChatOptions.Builder ob = effectiveDefaults.toBuilder();
                extraBody.forEach(ob::extraBody);
                effectiveDefaults = ob.build();
            }
            HttpChatModel.Config cfg = new HttpChatModel.Config(
                    info,
                    url,
                    headers,
                    timeouts,
                    maxSseFrameBytes,
                    httpProxy,
                    httpClient,
                    effectiveDefaults,
                    keySup,
                    interceptors);
            boolean official = isOfficialHttpsHost(cfg.baseUrl(), wire.officialHost);

            return switch (wire) {
                case OPENAI -> {
                    ApiMode mode =
                            apiMode != null ? apiMode : (official ? ApiMode.RESPONSES : ApiMode.CHAT_COMPLETIONS);
                    HttpChatModel.Protocol protocol = mode == ApiMode.RESPONSES
                            ? new OpenAiResponsesProtocol(info)
                            : new OpenAiChatProtocol(info);
                    yield new HttpChatModel(
                            cfg,
                            new HttpChatModel.Auth(
                                    official ? "OPENAI_API_KEY" : "", "Authorization", "Bearer ", Map.of(), official),
                            protocol);
                }
                case ANTHROPIC ->
                    new HttpChatModel(
                            cfg,
                            new HttpChatModel.Auth(
                                    official ? "ANTHROPIC_API_KEY" : "",
                                    "x-api-key",
                                    "",
                                    Map.of("anthropic-version", ANTHROPIC_VERSION),
                                    official),
                            new AnthropicProtocol(info));
                case GEMINI ->
                    new HttpChatModel(
                            cfg,
                            new HttpChatModel.Auth(
                                    official ? "GEMINI_API_KEY" : "", "x-goog-api-key", "", Map.of(), official),
                            new GeminiProtocol(info));
            };
        }

        private static boolean isOfficialHttpsHost(String url, String expectedHost) {
            try {
                URI uri = URI.create(url);
                return "https".equalsIgnoreCase(uri.getScheme()) && expectedHost.equalsIgnoreCase(uri.getHost());
            } catch (Exception e) {
                return false;
            }
        }
    }
}
