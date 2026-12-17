package io.github.bubbletea007.ji.ai;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Package-private JDK 21 HTTP/2 SSE {@link ChatModel} shared by OpenAI, Anthropic, and Gemini protocols. */
final class HttpChatModel implements ChatModel {
    static final int DEFAULT_MAX_SSE_FRAME_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;
    private static final int MAX_PROXIED_CLIENTS = 16;
    private static final Set<String> RETRYABLE_TYPES = Set.of(
            "overloaded_error",
            "rate_limit_error",
            "api_error",
            "server_error",
            "upstream_error",
            "resource_exhausted",
            "unavailable",
            "internal");
    private static final Set<String> RETRYABLE_CODES = Set.of(
            "rate_limit_exceeded",
            "slow_down",
            "server_error",
            "upstream_error",
            "service_unavailable",
            "temporarily_unavailable",
            "429",
            "503");
    private static final List<String> RETRYABLE_PHRASES = List.of(
            "temporarily unavailable",
            "upstream sse",
            "request rate increased too quickly",
            "overloaded",
            "too many requests");
    private static final HttpClient SHARED = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final LinkedHashMap<String, HttpClient> PROXIED = new LinkedHashMap<>(16, 0.75f, true);

    record Config(
            ModelInfo info,
            String baseUrl,
            Map<String, String> headers,
            Timeouts timeouts,
            int maxSseFrameBytes,
            String httpProxy,
            HttpClient httpClient,
            ChatOptions defaultOptions,
            Supplier<String> apiKeySupplier,
            List<HttpInterceptor> interceptors) {
        Config {
            Objects.requireNonNull(info, "info");
            Objects.requireNonNull(baseUrl, "baseUrl");
            baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            timeouts = timeouts == null ? Timeouts.defaults() : timeouts;
            maxSseFrameBytes = maxSseFrameBytes >= 1024 ? maxSseFrameBytes : DEFAULT_MAX_SSE_FRAME_BYTES;
            defaultOptions = defaultOptions == null ? ChatOptions.defaults() : defaultOptions;
            interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
            if (httpClient != null && httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Custom HttpClient must use Redirect.NEVER to prevent credential leakage (found: "
                                + httpClient.followRedirects() + ").");
            }
            if (httpProxy != null && !httpProxy.isBlank()) {
                parseProxyAddress(httpProxy.trim());
            }
        }
    }

    record Auth(String envVar, String header, String prefix, Map<String, String> requiredHeaders, boolean required) {
        Auth {
            envVar = envVar == null ? "" : envVar;
            header = Objects.requireNonNull(header, "header");
            prefix = prefix == null ? "" : prefix;
            requiredHeaders = requiredHeaders == null ? Map.of() : Map.copyOf(requiredHeaders);
        }
    }

    interface Protocol {
        URI endpoint(String baseUrl);

        Map<String, Object> buildBody(ChatModel.Request request);

        void onSseEvent(AssistantStream stream, String eventType, String data);
    }

    private final Config config;
    private final Auth auth;
    private final Protocol protocol;

    HttpChatModel(Config config, Auth auth, Protocol protocol) {
        this.config = Objects.requireNonNull(config, "config");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.protocol = Objects.requireNonNull(protocol, "protocol");
    }

    @Override
    public ModelInfo info() {
        return config.info();
    }

    @Override
    public Message.Assistant chat(
            ChatModel.Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        ChatOptions opts = config.defaultOptions().merge(request.options());
        ChatModel.Request req = new ChatModel.Request(config.info(), request.prompt(), opts, request.sessionId());
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        Consumer<AssistantEvent> emit = onEvent == null ? e -> {} : onEvent;

        Map<String, Object> body = new LinkedHashMap<>(protocol.buildBody(req));
        body.putAll(req.options().extraBody());
        HttpInterceptor.Call initial = new HttpInterceptor.Call(
                req, protocol.endpoint(config.baseUrl()), resolveInitialHeaders(), body, cancel, null, null);
        return Chain.execute(config.interceptors(), initial, call -> dispatch(call, emit));
    }

    @SuppressWarnings("try")
    private Message.Assistant dispatch(HttpInterceptor.Call call, Consumer<AssistantEvent> emit) {
        if (auth.required() && !hasAuthHeader(call.headers())) {
            throw new JiException(
                    JiException.Code.AUTH,
                    "Missing API key for " + config.info().provider() + "/"
                            + config.info().id());
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(call.endpoint())
                .POST(HttpRequest.BodyPublishers.ofString(JsonCodec.write(call.body()), StandardCharsets.UTF_8))
                .setHeader("Content-Type", "application/json")
                .setHeader("Accept", "text/event-stream");
        call.headers().forEach((k, v) -> {
            if (k != null && v != null && !k.equalsIgnoreCase("content-type")) rb.setHeader(k, v);
        });

        Timeouts timeouts = config.timeouts();
        long startNanos = System.nanoTime();
        boolean hasTotal = timeouts.total() != null;
        long totalDeadlineNanos = hasTotal ? startNanos + timeouts.total().toNanos() : 0L;

        CancellationToken cancel = call.cancellation();
        AssistantStream stream = new AssistantStream(config.info().id(), emit);
        HttpResponse<InputStream> resp =
                sendOnce(clientFor(config), rb.build(), timeouts, hasTotal, totalDeadlineNanos, cancel);

        long idleNanos = timeouts.idle() != null ? timeouts.idle().toNanos() : 0L;
        SseStream.Watchdog watchdog = (idleNanos > 0 || hasTotal)
                ? new SseStream.Watchdog(idleNanos, hasTotal, totalDeadlineNanos, resp.body())
                : null;
        try (InputStream in = resp.body();
                watchdog;
                CancellationToken.Subscription ignored = cancel.onCancel(() -> SseStream.closeQuietly(in))) {
            if (call.responseObserver() != null) {
                Map<String, List<String>> map = new LinkedHashMap<>();
                resp.headers().map().forEach((name, values) -> map.put(name, List.copyOf(values)));
                call.responseObserver().onResponse(resp.statusCode(), Collections.unmodifiableMap(map));
                if (watchdog != null) watchdog.touch();
            }
            if (hasTotal && System.nanoTime() - totalDeadlineNanos >= 0) {
                throw JiException.retryable(
                        JiException.Code.TIMEOUT,
                        "Total request timed out after " + timeouts.total() + " before reading the response body",
                        null,
                        null);
            }
            int st = resp.statusCode();
            if (st < 200 || st >= 300) {
                String err;
                try {
                    err = SseStream.readBounded(in, MAX_ERROR_BODY_BYTES);
                } catch (IOException e) {
                    if (cancel.isCancelled()
                            || (watchdog != null && watchdog.reason() != SseStream.Watchdog.Reason.NONE)) {
                        throw e;
                    }
                    err = "";
                }
                String msg = err.isBlank() ? "HTTP " + st : "HTTP " + st + ": " + err;
                var code = (st == 401 || st == 403) ? JiException.Code.AUTH : JiException.Code.PROVIDER;
                boolean retryable = isRetryableStatus(st, resp.headers());
                Duration retryAfter = retryable ? parseRetryAfter(resp.headers()) : null;
                throw new JiException(code, msg, null, retryable, retryAfter);
            }
            SseStream.read(
                    in,
                    resp.headers(),
                    cancel,
                    stream,
                    protocol,
                    call.sseObserver(),
                    watchdog,
                    hasTotal,
                    totalDeadlineNanos,
                    timeouts.total(),
                    config.maxSseFrameBytes());
        } catch (IOException e) {
            if (cancel.isCancelled()) {
                throw new JiException(JiException.Code.ABORTED, "Request aborted", e);
            }
            if (watchdog != null) {
                SseStream.Watchdog.Reason reason = watchdog.reason();
                if (reason == SseStream.Watchdog.Reason.TOTAL) {
                    throw JiException.retryable(
                            JiException.Code.TIMEOUT, "Total request timed out after " + timeouts.total(), e, null);
                }
                if (reason == SseStream.Watchdog.Reason.IDLE) {
                    throw JiException.retryable(
                            JiException.Code.TIMEOUT, "Response body idle timed out after " + timeouts.idle(), e, null);
                }
            }
            throw JiException.retryable(JiException.Code.PROVIDER, "Response read failed: " + e.getMessage(), e, null);
        }
        return stream.finish(config.info().provider());
    }

    private Map<String, String> resolveInitialHeaders() {
        Map<String, String> headers = new LinkedHashMap<>(config.headers());
        if (!hasAuthHeader(headers)) {
            String supplied =
                    config.apiKeySupplier() != null ? config.apiKeySupplier().get() : null;
            String key = (supplied != null && !supplied.isBlank())
                    ? supplied
                    : (auth.envVar().isEmpty() ? null : System.getenv(auth.envVar()));
            if (key != null && !key.isBlank()) {
                headers.put(auth.header(), auth.prefix() + key);
            }
        }
        auth.requiredHeaders().forEach((name, value) -> {
            if (!containsHeaderIgnoreCase(headers, name)) {
                headers.put(name, value);
            }
        });
        return headers;
    }

    private static boolean containsHeaderIgnoreCase(Map<String, String> headers, String name) {
        for (String existing : headers.keySet()) {
            if (existing != null && existing.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private boolean hasAuthHeader(Map<String, String> headers) {
        return headers.keySet().stream()
                .anyMatch(h -> h.equalsIgnoreCase(auth.header()) || h.equalsIgnoreCase("authorization"));
    }

    @SuppressWarnings("try")
    private static HttpResponse<InputStream> sendOnce(
            HttpClient client,
            HttpRequest request,
            Timeouts timeouts,
            boolean hasTotal,
            long totalDeadlineNanos,
            CancellationToken cancel) {
        cancel.throwIfCancelled();
        AtomicBoolean abandoned = new AtomicBoolean();
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        future.whenComplete((resp, err) -> {
            if (abandoned.get() && resp != null) {
                SseStream.closeQuietly(resp.body());
            }
        });
        try (CancellationToken.Subscription ignored = cancel.onCancel(() -> {
            abandoned.set(true);
            future.cancel(true);
        })) {
            long waitNanos = computeHeaderWaitNanos(timeouts, hasTotal, totalDeadlineNanos);
            if (waitNanos < 0) {
                abandoned.set(true);
                future.cancel(true);
                throw JiException.retryable(
                        JiException.Code.TIMEOUT, "Total request timed out after " + timeouts.total(), null, null);
            }
            HttpResponse<InputStream> response =
                    waitNanos == Long.MAX_VALUE ? future.get() : future.get(waitNanos, TimeUnit.NANOSECONDS);
            if (abandoned.get() || cancel.isCancelled()) {
                SseStream.closeQuietly(response.body());
                throw new JiException(JiException.Code.ABORTED, "Request aborted");
            }
            return response;
        } catch (TimeoutException e) {
            abandoned.set(true);
            future.cancel(true);
            closeIfDone(future);
            boolean totalExceeded = hasTotal && System.nanoTime() - totalDeadlineNanos >= 0;
            String msg = totalExceeded
                    ? "Total request timed out after " + timeouts.total()
                    : "HTTP response headers (TTFB) timed out after " + timeouts.ttfb();
            throw JiException.retryable(JiException.Code.TIMEOUT, msg, e, null);
        } catch (CancellationException e) {
            abandoned.set(true);
            closeIfDone(future);
            throw new JiException(JiException.Code.ABORTED, "Request aborted", e);
        } catch (InterruptedException e) {
            abandoned.set(true);
            future.cancel(true);
            closeIfDone(future);
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "Request interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cancel.isCancelled()) throw new JiException(JiException.Code.ABORTED, "Request aborted", cause);
            if (cause instanceof HttpTimeoutException timeoutEx) {
                throw JiException.retryable(
                        JiException.Code.TIMEOUT, "HTTP request timed out: " + timeoutEx.getMessage(), timeoutEx, null);
            }
            if (cause instanceof IOException io) {
                throw JiException.retryable(
                        JiException.Code.PROVIDER, "HTTP request failed: " + io.getMessage(), io, null);
            }
            if (cause instanceof JiException ji) throw ji;
            throw new JiException(JiException.Code.PROVIDER, "HTTP request failed: " + cause.getMessage(), cause);
        }
    }

    private static void closeIfDone(CompletableFuture<HttpResponse<InputStream>> future) {
        if (future.isDone() && !future.isCancelled() && !future.isCompletedExceptionally()) {
            HttpResponse<InputStream> resp = future.getNow(null);
            if (resp != null) SseStream.closeQuietly(resp.body());
        }
    }

    private static long computeHeaderWaitNanos(Timeouts timeouts, boolean hasTotal, long totalDeadlineNanos) {
        long wait = Long.MAX_VALUE;
        if (timeouts.ttfb() != null) {
            wait = Math.min(wait, timeouts.ttfb().toNanos());
        }
        if (hasTotal) {
            long rem = totalDeadlineNanos - System.nanoTime();
            if (rem <= 0) return -1L;
            wait = Math.min(wait, rem);
        }
        return wait;
    }

    private static boolean isRetryableStatus(int st, HttpHeaders h) {
        String hint = h.firstValue("x-should-retry").map(String::trim).orElse("");
        if ("true".equalsIgnoreCase(hint)) return true;
        if ("false".equalsIgnoreCase(hint)) return false;
        return st == 408 || st == 409 || st == 429 || st >= 500;
    }

    static JiException streamError(String type, String code, String message) {
        boolean retryable = isRetryableStreamError(type, code, message);
        return new JiException(JiException.Code.PROVIDER, message, null, retryable, null);
    }

    @SuppressWarnings("unchecked")
    static void appendGroupedRole(
            List<Map<String, Object>> out, String role, String field, List<Map<String, Object>> items) {
        if (!out.isEmpty() && role.equals(out.getLast().get("role"))) {
            ((List<Map<String, Object>>) out.getLast().get(field)).addAll(items);
        } else {
            out.add(Map.of("role", role, field, new java.util.ArrayList<>(items)));
        }
    }

    static String toDataUri(String data, String mimeType, String fallbackMime) {
        if (data.regionMatches(true, 0, "data:", 0, 5)) return data;
        String mime = (mimeType == null || mimeType.isBlank()) ? fallbackMime : mimeType;
        return "data:" + mime + ";base64," + data;
    }

    static String toRawBase64(String data) {
        if (data.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = data.indexOf(',');
            if (comma >= 0) return data.substring(comma + 1);
        }
        return data;
    }

    /** Classifies transient inline SSE/gateway error frames eligible for pre-first-delta retry. */
    static boolean isRetryableStreamError(String type, String code, String message) {
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
        if (RETRYABLE_TYPES.contains(t) || RETRYABLE_CODES.contains(c)) return true;
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        for (String phrase : RETRYABLE_PHRASES) {
            if (m.contains(phrase)) return true;
        }
        return false;
    }

    private static Duration parseRetryAfter(HttpHeaders h) {
        Long ms = h.firstValue("retry-after-ms")
                .map(s -> parseNumber(s, 1))
                .orElseGet(() -> h.firstValue("retry-after")
                        .map(HttpChatModel::parseRetryAfterValue)
                        .orElse(null));
        return ms == null ? null : Duration.ofMillis(Math.max(0, ms));
    }

    private static Long parseRetryAfterValue(String s) {
        Long seconds = parseNumber(s, 1000);
        if (seconds != null) return seconds;
        try {
            Instant target = ZonedDateTime.parse(s.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
            return Math.max(0L, Duration.between(Instant.now(), target).toMillis());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Long parseNumber(String s, double scale) {
        try {
            return (long) (Double.parseDouble(s.trim()) * scale);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static HttpClient clientFor(Config config) {
        if (config.httpClient() != null) return config.httpClient();
        String proxy = config.httpProxy();
        if (proxy == null || proxy.isBlank()) return SHARED;
        String key = proxy.trim();
        synchronized (PROXIED) {
            HttpClient cached = PROXIED.get(key);
            if (cached != null) return cached;
            HttpClient created = buildProxiedClient(key);
            PROXIED.put(key, created);
            if (PROXIED.size() > MAX_PROXIED_CLIENTS) {
                var it = PROXIED.entrySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            return created;
        }
    }

    static InetSocketAddress parseProxyAddress(String p) {
        URI u;
        try {
            u = URI.create(p.contains("://") ? p : "http://" + p);
        } catch (IllegalArgumentException e) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "Invalid httpProxy: " + SecretRedactor.redactUrl(p), e);
        }
        String sch = u.getScheme() == null ? "http" : u.getScheme().toLowerCase(Locale.ROOT);
        if (u.getHost() == null || (!"http".equals(sch) && !"https".equals(sch))) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Invalid httpProxy: " + SecretRedactor.redactUrl(p));
        }
        int port = u.getPort() > 0 ? u.getPort() : ("https".equals(sch) ? 443 : 80);
        return new InetSocketAddress(u.getHost(), port);
    }

    private static HttpClient buildProxiedClient(String p) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(parseProxyAddress(p)))
                .build();
    }
}
