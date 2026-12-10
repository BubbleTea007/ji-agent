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
 * Stack-scoped around-interceptor for HTTP-backed {@link ChatModel}s, symmetric with
 * {@code AgentInterceptor} and {@code SessionInterceptor}.
 *
 * <p>Wraps the full HTTP + SSE streaming lifecycle in a single call stack frame—natively supporting
 * OpenTelemetry spans, TTFT/stream duration metrics, dynamic auth/header/body transformation, and
 * fault-isolated response/SSE frame observation.
 */
@FunctionalInterface
public interface HttpInterceptor {

    @FunctionalInterface
    interface Chain {
        Message.Assistant proceed(Call call);
    }

    @FunctionalInterface
    interface ResponseObserver {
        void onResponse(int status, Map<String, List<String>> headers);
    }

    @FunctionalInterface
    interface SseObserver {
        void onEvent(String eventType, String data);
    }

    /** Immutable per-request transport context flowing through the {@link HttpInterceptor} chain. */
    record Call(
            ChatModel.Request request,
            URI endpoint,
            Map<String, String> headers,
            Map<String, Object> body,
            CancellationToken cancellation,
            ResponseObserver responseObserver,
            SseObserver sseObserver) {

        public Call {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(endpoint, "endpoint");
            headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            body = JsonCodec.immutableMap(body);
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            responseObserver = wrapResponse(responseObserver);
            sseObserver = wrapSse(sseObserver);
        }

        public Call withEndpoint(URI updated) {
            return new Call(request, updated, headers, body, cancellation, responseObserver, sseObserver);
        }

        /** Sets or removes (when {@code value == null}) an HTTP header case-insensitively. */
        public Call withHeader(String name, String value) {
            Objects.requireNonNull(name, "name");
            Map<String, String> copy = new LinkedHashMap<>(headers);
            copy.keySet().removeIf(k -> k.equalsIgnoreCase(name));
            if (value != null) copy.put(name, value);
            return new Call(request, endpoint, copy, body, cancellation, responseObserver, sseObserver);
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
            Map<String, Object> copy = new LinkedHashMap<>(body);
            if (value == null) copy.remove(key);
            else copy.put(key, value);
            return new Call(request, endpoint, headers, copy, cancellation, responseObserver, sseObserver);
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
            ResponseObserver safe = wrapResponse(observer);
            ResponseObserver prev = this.responseObserver;
            ResponseObserver merged = prev == null
                    ? safe
                    : (SafeResponseObserver) (status, h) -> {
                        prev.onResponse(status, h);
                        safe.onResponse(status, h);
                    };
            return new Call(request, endpoint, headers, body, cancellation, merged, sseObserver);
        }

        /** Attaches a fault-isolated observer notified for each parsed raw SSE frame. */
        public Call onSseEvent(SseObserver observer) {
            Objects.requireNonNull(observer, "observer");
            SseObserver safe = wrapSse(observer);
            SseObserver prev = this.sseObserver;
            SseObserver merged = prev == null
                    ? safe
                    : (SafeSseObserver) (ev, data) -> {
                        prev.onEvent(ev, data);
                        safe.onEvent(ev, data);
                    };
            return new Call(request, endpoint, headers, body, cancellation, responseObserver, merged);
        }

        private static ResponseObserver wrapResponse(ResponseObserver delegate) {
            if (delegate == null || delegate instanceof SafeResponseObserver) return delegate;
            return (SafeResponseObserver) (status, headers) -> {
                try {
                    delegate.onResponse(status, headers);
                } catch (RuntimeException ignored) {
                }
            };
        }

        private static SseObserver wrapSse(SseObserver delegate) {
            if (delegate == null || delegate instanceof SafeSseObserver) return delegate;
            return (SafeSseObserver) (eventType, data) -> {
                try {
                    delegate.onEvent(eventType, data);
                } catch (RuntimeException ignored) {
                }
            };
        }
    }

    Message.Assistant intercept(Call call, Chain next);

    default HttpInterceptor andThen(HttpInterceptor after) {
        Objects.requireNonNull(after, "after");
        return (call, next) -> intercept(call, c -> after.intercept(c, next));
    }

    /** Convenience factory transforming the outgoing {@link Call} before dispatch. */
    static HttpInterceptor beforeRequest(UnaryOperator<Call> transform) {
        Objects.requireNonNull(transform, "transform");
        return (call, next) -> {
            Call updated = transform.apply(call);
            return next.proceed(updated != null ? updated : call);
        };
    }
}

@FunctionalInterface
interface SafeResponseObserver extends HttpInterceptor.ResponseObserver {}

@FunctionalInterface
interface SafeSseObserver extends HttpInterceptor.SseObserver {}
