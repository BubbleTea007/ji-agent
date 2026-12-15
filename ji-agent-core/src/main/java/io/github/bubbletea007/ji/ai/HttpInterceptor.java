package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Stack-scoped around-interceptor for HTTP-backed {@link ChatModel}s, sharing {@link Chain} with
 * {@code AgentInterceptor} and {@code SessionInterceptor}.
 */
@FunctionalInterface
public interface HttpInterceptor extends Chain.Step<HttpInterceptor.Call, Message.Assistant> {

    @FunctionalInterface
    interface ResponseObserver {
        void onResponse(int status, Map<String, List<String>> headers);
    }

    @FunctionalInterface
    interface SseObserver {
        void onEvent(String eventType, String data);
    }

    /** Immutable per-request transport context flowing through the {@link HttpInterceptor} chain. */
    final class Call {
        private final ChatModel.Request request;
        private final URI endpoint;
        private final Map<String, String> headers;
        private final Map<String, Object> body;
        private final CancellationToken cancellation;
        private final ResponseObserver responseObserver;
        private final SseObserver sseObserver;

        public Call(
                ChatModel.Request request,
                URI endpoint,
                Map<String, String> headers,
                Map<String, Object> body,
                CancellationToken cancellation,
                ResponseObserver responseObserver,
                SseObserver sseObserver) {
            this.request = Objects.requireNonNull(request, "request");
            this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
            this.headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            this.body = JsonCodec.immutableMap(body);
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.responseObserver = responseObserver;
            this.sseObserver = sseObserver;
        }

        public ChatModel.Request request() {
            return request;
        }

        public URI endpoint() {
            return endpoint;
        }

        public Map<String, String> headers() {
            return headers;
        }

        public Map<String, Object> body() {
            return body;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public ResponseObserver responseObserver() {
            return responseObserver;
        }

        public SseObserver sseObserver() {
            return sseObserver;
        }

        public Call withEndpoint(URI updated) {
            return new Call(request, updated, headers, body, cancellation, responseObserver, sseObserver);
        }

        /** Sets or removes (when {@code value == null}) an HTTP header case-insensitively. */
        public Call withHeader(String name, String value) {
            Objects.requireNonNull(name, "name");
            return withHeaders(copy -> {
                copy.keySet().removeIf(k -> k.equalsIgnoreCase(name));
                if (value != null) copy.put(name, value);
            });
        }

        public Call withHeaders(Consumer<Map<String, String>> mutator) {
            Objects.requireNonNull(mutator, "mutator");
            Map<String, String> copy = new LinkedHashMap<>(headers);
            mutator.accept(copy);
            return new Call(request, endpoint, copy, body, cancellation, responseObserver, sseObserver);
        }

        /** Sets or removes (when {@code value == null}) a top-level JSON request-body field. */
        public Call withBody(String key, Object value) {
            Objects.requireNonNull(key, "key");
            return withBody(copy -> {
                if (value == null) copy.remove(key);
                else copy.put(key, value);
            });
        }

        public Call withBody(Consumer<Map<String, Object>> mutator) {
            Objects.requireNonNull(mutator, "mutator");
            Map<String, Object> copy = new LinkedHashMap<>(body);
            mutator.accept(copy);
            return new Call(request, endpoint, headers, copy, cancellation, responseObserver, sseObserver);
        }

        /** Attaches a fault-isolated observer notified when the HTTP status and headers arrive. */
        public Call onResponse(ResponseObserver observer) {
            Objects.requireNonNull(observer, "observer");
            ResponseObserver safe = (status, h) -> runSafe(() -> observer.onResponse(status, h));
            ResponseObserver prev = this.responseObserver;
            ResponseObserver merged = prev == null
                    ? safe
                    : (status, h) -> {
                        prev.onResponse(status, h);
                        safe.onResponse(status, h);
                    };
            return new Call(request, endpoint, headers, body, cancellation, merged, sseObserver);
        }

        /** Attaches a fault-isolated observer notified for each parsed raw SSE frame. */
        public Call onSseEvent(SseObserver observer) {
            Objects.requireNonNull(observer, "observer");
            SseObserver safe = (ev, data) -> runSafe(() -> observer.onEvent(ev, data));
            SseObserver prev = this.sseObserver;
            SseObserver merged = prev == null
                    ? safe
                    : (ev, data) -> {
                        prev.onEvent(ev, data);
                        safe.onEvent(ev, data);
                    };
            return new Call(request, endpoint, headers, body, cancellation, responseObserver, merged);
        }

        @Override
        public String toString() {
            return "HttpInterceptor.Call[endpoint=" + endpoint + ", headers="
                    + SecretRedactor.redactStringMap(headers) + ", bodyKeys=" + body.keySet()
                    + ", cancelled=" + cancellation.isCancelled() + "]";
        }
    }

    @Override
    Message.Assistant intercept(Call call, Chain<Call, Message.Assistant> next);

    default HttpInterceptor andThen(HttpInterceptor after) {
        Objects.requireNonNull(after, "after");
        return (call, next) -> intercept(call, c -> after.intercept(c, next));
    }

    static HttpInterceptor beforeRequest(UnaryOperator<Call> transform) {
        Objects.requireNonNull(transform, "transform");
        return (call, next) -> {
            Call updated = transform.apply(call);
            return next.proceed(updated != null ? updated : call);
        };
    }

    private static void runSafe(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
        }
    }
}
