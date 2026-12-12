package io.github.bubbletea007.ji.ai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Unified provider-agnostic streaming LLM interface designed natively for Java 21 virtual threads:
 * streams delta events synchronously via {@code onEvent} with zero intermediate queues or extra
 * thread hops, then returns the finalized {@link Message.Assistant}.
 */
public interface ChatModel {

    /** Immutable per-call request envelope passed to {@link #chat}. */
    record Request(ModelInfo model, Prompt prompt, ChatOptions options, String sessionId) {
        public Request {
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(prompt, "prompt");
            options = options == null ? ChatOptions.defaults() : options;
        }

        public Request(ModelInfo model, Prompt prompt, ChatOptions options) {
            this(model, prompt, options, null);
        }

        public Request withPrompt(Prompt updated) {
            return new Request(model, updated, options, sessionId);
        }

        public Request withOptions(ChatOptions updated) {
            return new Request(model, prompt, updated, sessionId);
        }
    }

    /** Model metadata (provider, id, context window, reasoning capability). */
    ModelInfo info();

    /** Streams a model response into {@code onEvent} and returns the finalized assistant message. */
    Message.Assistant chat(Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent);

    default Message.Assistant chat(Prompt prompt, ChatOptions options, Consumer<AssistantEvent> onEvent) {
        return chat(prompt, options, CancellationToken.none(), onEvent);
    }

    default Message.Assistant chat(
            Prompt prompt, ChatOptions options, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        return chat(new Request(info(), prompt, options, null), cancellation, onEvent);
    }

    default Message.Assistant complete(Prompt prompt) {
        return chat(prompt, ChatOptions.defaults(), CancellationToken.none(), e -> {});
    }

    default Message.Assistant complete(Prompt prompt, ChatOptions options) {
        return chat(prompt, options, CancellationToken.none(), e -> {});
    }

    default Message.Assistant complete(Prompt prompt, ChatOptions options, CancellationToken cancellation) {
        return chat(prompt, options, cancellation, e -> {});
    }

    default <T> T complete(Prompt prompt, Class<T> outputType) {
        return complete(prompt, ChatOptions.defaults(), TypeToken.of(outputType));
    }

    default <T> T complete(Prompt prompt, TypeToken<T> outputType) {
        return complete(prompt, ChatOptions.defaults(), outputType);
    }

    default <T> T complete(Prompt prompt, ChatOptions options, Class<T> outputType) {
        return complete(prompt, options, CancellationToken.none(), TypeToken.of(outputType));
    }

    default <T> T complete(Prompt prompt, ChatOptions options, TypeToken<T> outputType) {
        return complete(prompt, options, CancellationToken.none(), outputType);
    }

    default <T> T complete(Prompt prompt, ChatOptions options, CancellationToken cancellation, Class<T> outputType) {
        return complete(prompt, options, cancellation, TypeToken.of(outputType));
    }

    default <T> T complete(
            Prompt prompt, ChatOptions options, CancellationToken cancellation, TypeToken<T> outputType) {
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(outputType, "outputType");
        ChatOptions withFormat = (options == null ? ChatOptions.defaults() : options)
                .toBuilder().responseFormat(outputType.jsonSchema()).build();
        Message.Assistant reply = complete(prompt, withFormat, cancellation);
        if (reply.isRefusal()) {
            throw new JiException(
                    JiException.Code.GUARDRAIL,
                    reply.errorMessage() != null && !reply.errorMessage().isBlank()
                            ? "Model refused structured output request: " + reply.errorMessage()
                            : "Model refused structured output request");
        }
        return outputType.parse(reply);
    }

    /**
     * Returns a stream-safe retrying wrapper using {@link RetryPolicy#of(int)} default backoff settings.
     */
    default ChatModel withRetry(int maxRetries) {
        return withRetry(RetryPolicy.of(maxRetries));
    }

    /**
     * Returns a stream-safe retrying wrapper using {@code policy}: retries retryable
     * {@link JiException}s with jittered exponential backoff (honoring capped {@code Retry-After})
     * ONLY if no {@link AssistantEvent} has been emitted yet, preventing duplicate mid-stream output.
     */
    default ChatModel withRetry(RetryPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (policy.maxRetries() == 0) return this;
        ChatModel self = this;
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return self.info();
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
                Consumer<AssistantEvent> sink = onEvent == null ? e -> {} : onEvent;
                int attempt = 0;
                while (true) {
                    AtomicBoolean emitted = new AtomicBoolean();
                    try {
                        return self.chat(request, cancel, ev -> {
                            emitted.set(true);
                            sink.accept(ev);
                        });
                    } catch (JiException err) {
                        if (!err.retryable() || emitted.get() || attempt >= policy.maxRetries()) throw err;
                        attempt++;
                        Duration delay = policy.computeDelay(attempt, err.retryAfter());
                        cancel.sleep(delay);
                    }
                }
            }
        };
    }

    /**
     * Returns a failover wrapper that tries {@code this} followed by {@code backups} in order when a
     * model fails with a non-abort {@link JiException} before emitting any {@link AssistantEvent}.
     */
    default ChatModel withFallback(ChatModel... backups) {
        Objects.requireNonNull(backups, "backups");
        return withFallback(List.of(backups));
    }

    /**
     * Returns a failover wrapper that tries {@code this} followed by {@code backups} in order when a
     * model fails with a non-abort {@link JiException} before emitting any {@link AssistantEvent}.
     */
    default ChatModel withFallback(List<ChatModel> backups) {
        Objects.requireNonNull(backups, "backups");
        List<ChatModel> chain = new ArrayList<>(1 + backups.size());
        chain.add(this);
        for (ChatModel backup : backups) {
            chain.add(Objects.requireNonNull(backup, "backup"));
        }
        if (chain.size() == 1) return this;
        List<ChatModel> immutableChain = List.copyOf(chain);
        ChatModel primary = this;
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return primary.info();
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                Consumer<AssistantEvent> sink = onEvent == null ? e -> {} : onEvent;
                CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
                JiException lastError = null;
                for (int i = 0; i < immutableChain.size(); i++) {
                    ChatModel target = immutableChain.get(i);
                    AtomicBoolean emitted = new AtomicBoolean();
                    Request targetReq = target == primary
                            ? request
                            : new Request(target.info(), request.prompt(), request.options(), request.sessionId());
                    try {
                        return target.chat(targetReq, cancel, ev -> {
                            emitted.set(true);
                            sink.accept(ev);
                        });
                    } catch (JiException err) {
                        if (err.code() == JiException.Code.ABORTED || emitted.get() || i == immutableChain.size() - 1) {
                            throw err;
                        }
                        lastError = err;
                    }
                }
                throw lastError != null
                        ? lastError
                        : new JiException(JiException.Code.PROVIDER, "All fallback models failed");
            }
        };
    }

    /** Dynamically resolves a {@link ChatModel} per request (for multi-tenant or hot-swapped routing). */
    static ChatModel dynamic(ModelInfo defaultInfo, java.util.function.Function<Request, ChatModel> router) {
        Objects.requireNonNull(defaultInfo, "defaultInfo");
        Objects.requireNonNull(router, "router");
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return defaultInfo;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                ChatModel target = Objects.requireNonNull(router.apply(request), "router returned null ChatModel");
                return target.chat(
                        new Request(target.info(), request.prompt(), request.options(), request.sessionId()),
                        cancellation,
                        onEvent);
            }
        };
    }
}
