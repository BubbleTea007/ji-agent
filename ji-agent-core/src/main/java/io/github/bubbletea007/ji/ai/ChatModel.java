package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Stateless, provider-agnostic chat model SPI designed natively for Java 21 virtual threads:
 * streams delta events synchronously via {@code onEvent} with zero intermediate queues or extra
 * thread hops.
 */
public interface ChatModel {

    /** Immutable snapshot of a single model invocation. */
    record Request(ModelInfo model, Context context, ChatOptions options, String sessionId) {
        public Request {
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(context, "context");
            options = options == null ? ChatOptions.defaults() : options;
        }

        public Request(ModelInfo model, Context context, ChatOptions options) {
            this(model, context, options, null);
        }

        public Request withContext(Context updated) {
            return new Request(model, updated, options, sessionId);
        }

        public Request withOptions(ChatOptions updated) {
            return new Request(model, context, updated, sessionId);
        }

        public Request withSessionId(String id) {
            return new Request(model, context, options, id);
        }
    }

    ModelInfo info();

    /** Executes one model turn from a canonical {@link Request}, pushing incremental {@link AssistantEvent}s. */
    Message.Assistant chat(Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent);

    default Message.Assistant chat(
            Context context, ChatOptions options, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        return chat(new Request(info(), context, options), cancellation, onEvent);
    }

    default Message.Assistant chat(Context context, ChatOptions options, Consumer<AssistantEvent> onEvent) {
        return chat(new Request(info(), context, options), CancellationToken.none(), onEvent);
    }

    default Message.Assistant complete(Context context) {
        return chat(new Request(info(), context, ChatOptions.defaults()), CancellationToken.none(), null);
    }

    default Message.Assistant complete(Context context, ChatOptions options) {
        return chat(new Request(info(), context, options), CancellationToken.none(), null);
    }

    default <T> T complete(Context context, Class<T> outputType) {
        return complete(context, ChatOptions.defaults(), TypeToken.of(outputType));
    }

    default <T> T complete(Context context, TypeToken<T> outputType) {
        return complete(context, ChatOptions.defaults(), outputType);
    }

    default <T> T complete(Context context, ChatOptions options, Class<T> outputType) {
        return complete(context, options, TypeToken.of(outputType));
    }

    default <T> T complete(Context context, ChatOptions options, TypeToken<T> outputType) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(outputType, "outputType");
        ChatOptions withFormat = (options == null ? ChatOptions.defaults() : options)
                .toBuilder().responseFormat(outputType.jsonSchema()).build();
        return outputType.parse(complete(context, withFormat));
    }

    /**
     * Wraps this model with the single stream-safe retry layer on retryable provider/timeout
     * failures (honoring {@link JiException#retryable()} and {@link JiException#retryAfter()}).
     * Retries occur only if no {@link AssistantEvent} delta has been emitted yet.
     */
    default ChatModel withRetry(int maxAttempts) {
        int limit = Math.max(1, maxAttempts);
        ChatModel primary = this;
        return wrap(primary::info, (request, cancellation, onEvent) -> {
            CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
            JiException last = null;
            for (int i = 0; i < limit; i++) {
                cancel.throwIfCancelled();
                AtomicBoolean emitted = new AtomicBoolean();
                try {
                    return primary.chat(request, cancel, trackEmitted(onEvent, emitted));
                } catch (JiException e) {
                    if (emitted.get() || (!e.retryable() && !e.is(JiException.Code.TIMEOUT))) throw e;
                    last = e;
                    if (i + 1 < limit) cancel.sleep(computeRetryDelay(e, i));
                }
            }
            throw last;
        });
    }

    /**
     * Wraps this model with a stream-safe fallback to {@code backup} on provider/timeout/auth
     * errors. Falls back only if no {@link AssistantEvent} delta has been emitted yet.
     */
    default ChatModel withFallback(ChatModel backup) {
        Objects.requireNonNull(backup, "backup");
        ChatModel primary = this;
        return wrap(primary::info, (request, cancellation, onEvent) -> {
            CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
            cancel.throwIfCancelled();
            AtomicBoolean emitted = new AtomicBoolean();
            try {
                return primary.chat(request, cancel, trackEmitted(onEvent, emitted));
            } catch (JiException e) {
                boolean eligible = e.is(JiException.Code.PROVIDER)
                        || e.is(JiException.Code.TIMEOUT)
                        || e.is(JiException.Code.AUTH);
                if (emitted.get() || !eligible) throw e;
                cancel.throwIfCancelled();
                return backup.chat(
                        new Request(backup.info(), request.context(), request.options(), request.sessionId()),
                        cancel,
                        onEvent);
            }
        });
    }

    /** Creates a virtual/routing {@link ChatModel} that selects a target physical model per request. */
    static ChatModel routed(ModelInfo virtualInfo, Function<Request, ChatModel> router) {
        Objects.requireNonNull(virtualInfo, "virtualInfo");
        Objects.requireNonNull(router, "router");
        return wrap(() -> virtualInfo, (request, cancellation, onEvent) -> {
            Objects.requireNonNull(request, "request");
            ChatModel target = Objects.requireNonNull(router.apply(request), "router returned null ChatModel");
            return target.chat(
                    new Request(target.info(), request.context(), request.options(), request.sessionId()),
                    cancellation,
                    onEvent);
        });
    }

    private static ChatModel wrap(Supplier<ModelInfo> info, ChatFn fn) {
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info.get();
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                return fn.call(request, cancellation, onEvent);
            }
        };
    }

    private static Consumer<AssistantEvent> trackEmitted(Consumer<AssistantEvent> onEvent, AtomicBoolean emitted) {
        return onEvent == null
                ? null
                : ev -> {
                    emitted.set(true);
                    onEvent.accept(ev);
                };
    }

    private static Duration computeRetryDelay(JiException e, int attempt) {
        Duration hinted = e.retryAfter();
        if (hinted != null) {
            if (hinted.toMillis() > 60_000) {
                throw new JiException(
                        JiException.Code.PROVIDER, "Retry delay exceeds 60s cap: " + hinted.toMillis() + "ms", e);
            }
            return hinted.isNegative() ? Duration.ZERO : hinted;
        }
        double exp = Math.min(0.5 * Math.pow(2, attempt), 8.0) * 1000.0;
        return Duration.ofMillis(
                (long) (exp * (1.0 - ThreadLocalRandom.current().nextDouble() * 0.25)));
    }
}

@FunctionalInterface
interface ChatFn {
    Message.Assistant call(ChatModel.Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent);
}
