package io.github.bubbletea007.ji.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;

/** Package-private JDK 21 HTTP/2 SSE {@link ChatModel} shared by OpenAI, Anthropic, and Gemini protocols. */
final class HttpChatModel implements ChatModel {
    private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;
    private static final int MAX_PROXIED_CLIENTS = 16;
    private static final HttpClient SHARED = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final Map<String, HttpClient> PROXIED =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, HttpClient> eldest) {
                    return size() > MAX_PROXIED_CLIENTS;
                }
            });

    record Config(
            ModelInfo info,
            String baseUrl,
            Map<String, String> headers,
            Duration timeout,
            String httpProxy,
            Integer defaultMaxTokens,
            Supplier<String> apiKeySupplier,
            List<HttpInterceptor> interceptors,
            Map<String, Object> extraBody) {
        Config {
            Objects.requireNonNull(info, "info");
            Objects.requireNonNull(baseUrl, "baseUrl");
            baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
            extraBody = JsonCodec.immutableMap(extraBody);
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
        ChatOptions opts = request.options();
        if ((opts.maxTokens() == null && config.defaultMaxTokens() != null)
                || !config.extraBody().isEmpty()) {
            ChatOptions defaults = new ChatOptions(
                    config.defaultMaxTokens(), null, null, List.of(), null, null, null, config.extraBody());
            opts = defaults.merge(opts);
        }
        ChatModel.Request req = new ChatModel.Request(config.info(), request.context(), opts, request.sessionId());
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        Consumer<AssistantEvent> emit = onEvent == null ? e -> {} : onEvent;

        HttpInterceptor.Call initial = new HttpInterceptor.Call(
                req,
                protocol.endpoint(config.baseUrl()),
                resolveInitialHeaders(),
                protocol.buildBody(req),
                cancel,
                null,
                null);

        HttpInterceptor.Chain chain = call -> dispatch(call, emit);
        List<HttpInterceptor> interceptors = config.interceptors();
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            HttpInterceptor interceptor = interceptors.get(i);
            HttpInterceptor.Chain next = chain;
            chain = call -> interceptor.intercept(call, next);
        }
        return chain.proceed(initial);
    }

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
        Duration timeout = config.timeout();
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) rb.timeout(timeout);
        call.headers().forEach((k, v) -> {
            if (k != null && v != null && !k.equalsIgnoreCase("content-type")) rb.setHeader(k, v);
        });

        CancellationToken cancel = call.cancellation();
        AssistantStream stream = new AssistantStream(config.info().id(), emit);
        HttpResponse<InputStream> resp =
                sendOnce(clientFor(config.httpProxy()), rb.build(), cancel, call.responseObserver());
        try (InputStream in = resp.body()) {
            Runnable closer = () -> closeQuietly(in);
            cancel.onCancel(closer);
            try {
                readSse(in, resp.headers(), cancel, stream, protocol, call.sseObserver());
            } finally {
                cancel.removeListener(closer);
            }
        } catch (IOException e) {
            throw cancel.isCancelled()
                    ? new JiException(JiException.Code.ABORTED, "Request aborted", e)
                    : JiException.retryable(
                            JiException.Code.PROVIDER, "Stream read failed: " + e.getMessage(), e, null);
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
        auth.requiredHeaders().forEach(headers::putIfAbsent);
        return headers;
    }

    private boolean hasAuthHeader(Map<String, String> headers) {
        return headers.keySet().stream()
                .anyMatch(h -> h.equalsIgnoreCase(auth.header()) || h.equalsIgnoreCase("authorization"));
    }

    private static HttpResponse<InputStream> sendOnce(
            HttpClient client,
            HttpRequest request,
            CancellationToken cancel,
            HttpInterceptor.ResponseObserver responseObserver) {
        cancel.throwIfCancelled();
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        Runnable onCancel = () -> future.cancel(true);
        cancel.onCancel(onCancel);
        try {
            HttpResponse<InputStream> resp = future.get();
            if (responseObserver != null) {
                Map<String, List<String>> map = new LinkedHashMap<>();
                resp.headers().map().forEach((name, values) -> map.put(name, List.copyOf(values)));
                responseObserver.onResponse(resp.statusCode(), Collections.unmodifiableMap(map));
            }
            int st = resp.statusCode();
            if (st >= 200 && st < 300) return resp;
            String err = readErrorBody(resp);
            String msg = err.isBlank() ? "HTTP " + st : "HTTP " + st + ": " + err;
            var code = (st == 401 || st == 403) ? JiException.Code.AUTH : JiException.Code.PROVIDER;
            boolean retryable = isRetryableStatus(st, resp.headers());
            Duration retryAfter = retryable ? parseRetryAfter(resp.headers()) : null;
            throw new JiException(code, msg, null, retryable, retryAfter);
        } catch (CancellationException e) {
            throw new JiException(JiException.Code.ABORTED, "Request aborted", e);
        } catch (InterruptedException e) {
            future.cancel(true);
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
        } finally {
            cancel.removeListener(onCancel);
        }
    }

    private static void readSse(
            InputStream body,
            HttpHeaders headers,
            CancellationToken cancel,
            AssistantStream stream,
            Protocol protocol,
            HttpInterceptor.SseObserver sseObserver)
            throws IOException {
        String contentType = headers.firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
        if (contentType.contains("application/json")) {
            String raw = readBounded(body, MAX_ERROR_BODY_BYTES).trim();
            if (!raw.isEmpty()) {
                JsonNode node = JsonCodec.parse(raw);
                if (node.hasNonNull("error")) {
                    JsonNode errNode = node.path("error");
                    String err = errNode.path("message").asString(raw);
                    boolean retryable = isRetryableStreamError(
                            errNode.path("type").asString(""),
                            errNode.path("code").asString(""),
                            err);
                    throw new JiException(JiException.Code.PROVIDER, "Provider error: " + err, null, retryable, null);
                }
            }
            throw new JiException(
                    JiException.Code.PROVIDER,
                    "Unexpected JSON response instead of SSE stream" + (raw.isEmpty() ? "" : ": " + raw));
        }
        BufferedReader r = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        String eventType = null;
        StringBuilder data = new StringBuilder();
        boolean firstLine = true;
        for (String line; (line = r.readLine()) != null; ) {
            cancel.throwIfCancelled();
            if (firstLine) {
                firstLine = false;
                if (line.startsWith("\uFEFF")) line = line.substring(1);
            }
            if (line.isEmpty()) {
                if (!data.isEmpty()) {
                    dispatchFrame(eventType, data.toString(), stream, protocol, sseObserver);
                    data.setLength(0);
                }
                eventType = null;
            } else if (line.startsWith("event:")) {
                eventType = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String chunk = line.substring(5);
                if (chunk.startsWith(" ")) chunk = chunk.substring(1);
                if (!data.isEmpty()) data.append('\n');
                data.append(chunk);
            }
        }
        if (!data.isEmpty()) dispatchFrame(eventType, data.toString(), stream, protocol, sseObserver);
    }

    private static void dispatchFrame(
            String eventType,
            String payload,
            AssistantStream stream,
            Protocol protocol,
            HttpInterceptor.SseObserver sseObserver) {
        if (sseObserver != null) sseObserver.onEvent(eventType, payload);
        if (payload == null || payload.isBlank() || "[DONE]".equals(payload.trim())) return;
        protocol.onSseEvent(stream, eventType, payload);
    }

    private static boolean isRetryableStatus(int st, HttpHeaders h) {
        String hint = h.firstValue("x-should-retry").map(String::trim).orElse("");
        if ("true".equalsIgnoreCase(hint)) return true;
        if ("false".equalsIgnoreCase(hint)) return false;
        return st == 408 || st == 409 || st == 429 || st >= 500;
    }

    /** Classifies transient inline SSE/gateway error frames eligible for pre-first-delta retry. */
    static boolean isRetryableStreamError(String type, String code, String message) {
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        String c = code == null ? "" : code.toLowerCase(Locale.ROOT);
        if (t.equals("overloaded_error")
                || t.equals("rate_limit_error")
                || t.equals("api_error")
                || t.equals("server_error")
                || t.equals("upstream_error")
                || t.equals("resource_exhausted")
                || t.equals("unavailable")
                || t.equals("internal")
                || c.equals("rate_limit_exceeded")
                || c.equals("slow_down")
                || c.equals("server_error")
                || c.equals("upstream_error")
                || c.equals("service_unavailable")
                || c.equals("temporarily_unavailable")
                || c.equals("429")
                || c.equals("503")) {
            return true;
        }
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        return m.contains("temporarily unavailable")
                || m.contains("upstream sse")
                || m.contains("request rate increased too quickly")
                || m.contains("overloaded")
                || m.contains("too many requests");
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

    private static String readErrorBody(HttpResponse<InputStream> resp) {
        try (InputStream in = resp.body()) {
            return readBounded(in, MAX_ERROR_BODY_BYTES);
        } catch (IOException ignored) {
            return "";
        }
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        byte[] buf = in.readNBytes(maxBytes);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static void closeQuietly(InputStream s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static HttpClient clientFor(String proxy) {
        if (proxy == null || proxy.isBlank()) return SHARED;
        String key = proxy.trim();
        synchronized (PROXIED) {
            HttpClient cached = PROXIED.get(key);
            if (cached != null) return cached;
            HttpClient created = buildProxiedClient(key);
            PROXIED.put(key, created);
            return created;
        }
    }

    private static HttpClient buildProxiedClient(String p) {
        URI u;
        try {
            u = URI.create(p.contains("://") ? p : "http://" + p);
        } catch (IllegalArgumentException e) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Invalid httpProxy: " + p, e);
        }
        String sch = u.getScheme() == null ? "http" : u.getScheme().toLowerCase(Locale.ROOT);
        if (u.getHost() == null || (!"http".equals(sch) && !"https".equals(sch))) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Invalid httpProxy: " + p);
        }
        int port = u.getPort() > 0 ? u.getPort() : ("https".equals(sch) ? 443 : 80);
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .proxy(ProxySelector.of(new InetSocketAddress(u.getHost(), port)))
                .build();
    }
}
