package io.github.bubbletea007.ji.ai;

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;

/** Package-private JDK 21 HTTP/2 SSE {@link ChatModel} shared by OpenAI, Anthropic, and Gemini protocols. */
final class HttpChatModel implements ChatModel {
    static final int DEFAULT_MAX_SSE_FRAME_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;
    private static final int READ_BUFFER_BYTES = 8 * 1024;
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
            Integer defaultMaxTokens,
            Supplier<String> apiKeySupplier,
            List<HttpInterceptor> interceptors,
            Map<String, Object> extraBody) {
        Config {
            Objects.requireNonNull(info, "info");
            Objects.requireNonNull(baseUrl, "baseUrl");
            baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            timeouts = timeouts == null ? Timeouts.defaults() : timeouts;
            maxSseFrameBytes = maxSseFrameBytes >= 1024 ? maxSseFrameBytes : DEFAULT_MAX_SSE_FRAME_BYTES;
            interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
            extraBody = JsonCodec.immutableMap(extraBody);
            if (httpClient != null && httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Custom HttpClient must use Redirect.NEVER to prevent credential leakage (found: "
                                + httpClient.followRedirects() + ").");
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
        ChatOptions opts = request.options();
        if ((opts.maxTokens() == null && config.defaultMaxTokens() != null)
                || !config.extraBody().isEmpty()) {
            ChatOptions defaults = new ChatOptions(
                    config.defaultMaxTokens(), null, null, List.of(), null, null, null, config.extraBody());
            opts = defaults.merge(opts);
        }
        ChatModel.Request req = new ChatModel.Request(config.info(), request.prompt(), opts, request.sessionId());
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        Consumer<AssistantEvent> emit = onEvent == null ? e -> {} : onEvent;

        Map<String, Object> body = new LinkedHashMap<>(protocol.buildBody(req));
        body.putAll(req.options().extraBody());
        HttpInterceptor.Call initial = new HttpInterceptor.Call(
                req, protocol.endpoint(config.baseUrl()), resolveInitialHeaders(), body, cancel, null, null);
        return Chain.execute(config.interceptors(), initial, call -> dispatch(call, emit));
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
        StreamWatchdog watchdog = (idleNanos > 0 || hasTotal)
                ? new StreamWatchdog(idleNanos, hasTotal, totalDeadlineNanos, resp.body())
                : null;
        try (InputStream in = resp.body();
                watchdog;
                CancellationToken.Subscription ignored = cancel.onCancel(() -> closeQuietly(in))) {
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
                    err = readBounded(in, MAX_ERROR_BODY_BYTES);
                } catch (IOException e) {
                    if (cancel.isCancelled() || (watchdog != null && watchdog.reason() != StreamWatchdog.Reason.NONE)) {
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
            readSse(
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
                StreamWatchdog.Reason reason = watchdog.reason();
                if (reason == StreamWatchdog.Reason.TOTAL) {
                    throw JiException.retryable(
                            JiException.Code.TIMEOUT, "Total request timed out after " + timeouts.total(), e, null);
                }
                if (reason == StreamWatchdog.Reason.IDLE) {
                    throw JiException.retryable(
                            JiException.Code.TIMEOUT, "Response body idle timed out after " + timeouts.idle(), e, null);
                }
            }
            throw JiException.retryable(JiException.Code.PROVIDER, "Response read failed: " + e.getMessage(), e, null);
        }
        return stream.finish(config.info().provider());
    }

    private static final class StreamWatchdog implements AutoCloseable {
        enum Reason {
            NONE,
            IDLE,
            TOTAL
        }

        private final long idleNanos;
        private final boolean hasTotal;
        private final long totalDeadlineNanos;
        private final InputStream stream;
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        private final AtomicReference<Reason> reason = new AtomicReference<>(Reason.NONE);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> pending = new AtomicReference<>();

        StreamWatchdog(long idleNanos, boolean hasTotal, long totalDeadlineNanos, InputStream stream) {
            this.idleNanos = idleNanos;
            this.hasTotal = hasTotal;
            this.totalDeadlineNanos = totalDeadlineNanos;
            this.stream = stream;
            long initial = nextDelayNanos(System.nanoTime());
            if (initial <= 0) {
                check();
            } else {
                arm(initial);
            }
        }

        void touch() {
            lastActivity.set(System.nanoTime());
        }

        Reason reason() {
            return reason.get();
        }

        private long nextDelayNanos(long now) {
            long delay = Long.MAX_VALUE;
            if (idleNanos > 0) {
                delay = Math.min(delay, idleNanos - (now - lastActivity.get()));
            }
            if (hasTotal) {
                delay = Math.min(delay, totalDeadlineNanos - now);
            }
            return delay;
        }

        private void arm(long delayNanos) {
            if (closed.get() || delayNanos == Long.MAX_VALUE) return;
            ScheduledFuture<?> next =
                    CancellationToken.schedule(this::check, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
            ScheduledFuture<?> prev = pending.getAndSet(next);
            if (prev != null) prev.cancel(false);
            if (closed.get()) next.cancel(false);
        }

        private void check() {
            if (closed.get()) return;
            long now = System.nanoTime();
            if (hasTotal && now - totalDeadlineNanos >= 0) {
                if (reason.compareAndSet(Reason.NONE, Reason.TOTAL)) closeQuietly(stream);
                return;
            }
            if (idleNanos > 0 && now - lastActivity.get() >= idleNanos) {
                if (reason.compareAndSet(Reason.NONE, Reason.IDLE)) closeQuietly(stream);
                return;
            }
            arm(nextDelayNanos(now));
        }

        @Override
        public void close() {
            closed.set(true);
            ScheduledFuture<?> f = pending.getAndSet(null);
            if (f != null) f.cancel(false);
        }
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
            Timeouts timeouts,
            boolean hasTotal,
            long totalDeadlineNanos,
            CancellationToken cancel) {
        cancel.throwIfCancelled();
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        try (CancellationToken.Subscription ignored = cancel.onCancel(() -> future.cancel(true))) {
            long waitNanos = computeHeaderWaitNanos(timeouts, hasTotal, totalDeadlineNanos);
            if (waitNanos < 0) {
                future.cancel(true);
                throw JiException.retryable(
                        JiException.Code.TIMEOUT, "Total request timed out after " + timeouts.total(), null, null);
            }
            return waitNanos == Long.MAX_VALUE ? future.get() : future.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            boolean totalExceeded = hasTotal && System.nanoTime() - totalDeadlineNanos >= 0;
            String msg = totalExceeded
                    ? "Total request timed out after " + timeouts.total()
                    : "HTTP response headers (TTFB) timed out after " + timeouts.ttfb();
            throw JiException.retryable(JiException.Code.TIMEOUT, msg, e, null);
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

    private static void readSse(
            InputStream body,
            HttpHeaders headers,
            CancellationToken cancel,
            AssistantStream stream,
            Protocol protocol,
            HttpInterceptor.SseObserver sseObserver,
            StreamWatchdog watchdog,
            boolean hasTotal,
            long totalDeadlineNanos,
            Duration totalBudget,
            int maxSseFrameBytes)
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
        BoundedLineReader reader = new BoundedLineReader(body, maxSseFrameBytes, watchdog);
        String eventType = null;
        StringBuilder data = new StringBuilder();
        int frameBytes = 0;
        boolean firstLine = true;
        for (String line; (line = reader.readLine()) != null; ) {
            cancel.throwIfCancelled();
            if (hasTotal && System.nanoTime() - totalDeadlineNanos >= 0) {
                throw JiException.retryable(
                        JiException.Code.TIMEOUT, "Total request timed out after " + totalBudget, null, null);
            }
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
                frameBytes = 0;
            } else if (line.startsWith("event:")) {
                eventType = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String chunk = line.substring(5);
                if (chunk.startsWith(" ")) chunk = chunk.substring(1);
                frameBytes += chunk.getBytes(StandardCharsets.UTF_8).length + (data.isEmpty() ? 0 : 1);
                if (frameBytes > maxSseFrameBytes) {
                    throw new JiException(
                            JiException.Code.PROVIDER,
                            "SSE frame exceeds maximum size (" + maxSseFrameBytes + " bytes)");
                }
                if (!data.isEmpty()) data.append('\n');
                data.append(chunk);
            }
        }
        if (!data.isEmpty()) dispatchFrame(eventType, data.toString(), stream, protocol, sseObserver);
    }

    /** Byte-bounded UTF-8 line reader preventing OOM on streams without newline delimiters. */
    private static final class BoundedLineReader {
        private final InputStream in;
        private final int maxLineBytes;
        private final StreamWatchdog watchdog;
        private final byte[] buf = new byte[READ_BUFFER_BYTES];
        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        private int pos;
        private int len;
        private boolean eof;

        BoundedLineReader(InputStream in, int maxLineBytes, StreamWatchdog watchdog) {
            this.in = in;
            this.maxLineBytes = maxLineBytes;
            this.watchdog = watchdog;
        }

        String readLine() throws IOException {
            if (eof && pos >= len) return null;
            lineBuf.reset();
            boolean sawAny = false;
            while (true) {
                if (pos >= len) {
                    int n = in.read(buf);
                    if (n < 0) {
                        eof = true;
                        return sawAny ? finishLine() : null;
                    }
                    if (watchdog != null) watchdog.touch();
                    pos = 0;
                    len = n;
                }
                sawAny = true;
                int start = pos;
                while (pos < len) {
                    byte b = buf[pos++];
                    if (b == '\n') {
                        int count = pos - start - 1;
                        appendChecked(start, count);
                        return finishLine();
                    }
                }
                appendChecked(start, pos - start);
            }
        }

        private void appendChecked(int offset, int count) {
            if (count <= 0) return;
            if (lineBuf.size() + count > maxLineBytes) {
                throw new JiException(
                        JiException.Code.PROVIDER, "SSE line exceeds maximum size (" + maxLineBytes + " bytes)");
            }
            lineBuf.write(buf, offset, count);
        }

        private String finishLine() {
            byte[] raw = lineBuf.toByteArray();
            int end = raw.length;
            if (end > 0 && raw[end - 1] == '\r') end--;
            return new String(raw, 0, end, StandardCharsets.UTF_8);
        }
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

    private static HttpClient clientFor(Config config) {
        if (config.httpClient() != null) return config.httpClient();
        String proxy = config.httpProxy();
        if (proxy == null || proxy.isBlank()) return SHARED;
        String key = proxy.trim();
        HttpClient evicted = null;
        HttpClient result;
        synchronized (PROXIED) {
            HttpClient cached = PROXIED.get(key);
            if (cached != null) return cached;
            result = buildProxiedClient(key);
            PROXIED.put(key, result);
            if (PROXIED.size() > MAX_PROXIED_CLIENTS) {
                var it = PROXIED.entrySet().iterator();
                if (it.hasNext()) {
                    evicted = it.next().getValue();
                    it.remove();
                }
            }
        }
        if (evicted != null) {
            HttpClient toClose = evicted;
            Thread.ofVirtual().name("ji-http-close").start(toClose::close);
        }
        return result;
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
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(new InetSocketAddress(u.getHost(), port)))
                .build();
    }
}
