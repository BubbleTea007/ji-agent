package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.TypeToken;

/**
 * Fluent single-run handle for streaming callbacks, per-request overrides, and typed structured
 * output. This handle is lazy: constructing it (via {@code Agent#stream} or
 * {@code AgentSession#stream}) performs no model call; execution starts only when
 * {@link #complete()} or {@link #completeAsync()} is invoked.
 */
public final class AgentStream {
    private final BooleanSupplier hasBaseTools;
    private final Executor executor;
    private final Function<Run.Config, AgentResponse> runner;
    private final List<Consumer<AgentEvent>> eventListeners = new ArrayList<>();
    private final List<AgentTool<?>> extraTools = new ArrayList<>();
    private final List<AgentInterceptor> extraInterceptors = new ArrayList<>();
    private ChatOptions optionOverrides;
    private CancellationToken cancellation;
    private String parentToolCallId;
    private UsageSink usageSink;
    private String sourcePrefix = "";
    private SessionCheckpoint resumeFrom;

    AgentStream(BooleanSupplier hasBaseTools, Executor executor, Function<Run.Config, AgentResponse> runner) {
        this.hasBaseTools = Objects.requireNonNull(hasBaseTools);
        this.executor = executor == null ? Agent.DEFAULT_EXECUTOR : executor;
        this.runner = Objects.requireNonNull(runner);
    }

    public AgentStream onEvent(Consumer<AgentEvent> h) {
        eventListeners.add(Objects.requireNonNull(h));
        return this;
    }

    public AgentStream onText(Consumer<String> h) {
        Objects.requireNonNull(h);
        return onEvent(e -> {
            if (e instanceof AgentEvent.MessageUpdate u && u.delta() instanceof AssistantEvent.TextDelta(var d)) {
                h.accept(d);
            }
        });
    }

    public AgentStream onThinking(Consumer<String> h) {
        Objects.requireNonNull(h);
        return onEvent(e -> {
            if (e instanceof AgentEvent.MessageUpdate u && u.delta() instanceof AssistantEvent.ThinkingDelta(var d)) {
                h.accept(d);
            }
        });
    }

    public AgentStream onToolCall(Consumer<Content.ToolCall> h) {
        Objects.requireNonNull(h);
        return onEvent(e -> {
            if (e instanceof AgentEvent.ToolExecutionStart(var tc, var ignored)) h.accept(tc);
        });
    }

    public AgentStream onToolResult(BiConsumer<Content.ToolCall, ToolResult> h) {
        Objects.requireNonNull(h);
        return onEvent(e -> {
            if (e instanceof AgentEvent.ToolExecutionEnd(var tc, var res, var ignoredMs, var ignoredParent)) {
                h.accept(tc, res);
            }
        });
    }

    public AgentStream onHandoff(Consumer<AgentEvent.Handoff> h) {
        Objects.requireNonNull(h);
        return onEvent(e -> {
            if (e instanceof AgentEvent.Handoff handoff) h.accept(handoff);
        });
    }

    public AgentStream options(ChatOptions opts) {
        optionOverrides = opts == null ? null : (optionOverrides == null ? opts : optionOverrides.merge(opts));
        return this;
    }

    public AgentStream tools(AgentTool<?>... tools) {
        if (tools != null) for (var t : tools) extraTools.add(Objects.requireNonNull(t));
        return this;
    }

    public AgentStream toolsFrom(Object target) {
        extraTools.addAll(AgentTools.from(target));
        return this;
    }

    public AgentStream interceptor(AgentInterceptor i) {
        extraInterceptors.add(Objects.requireNonNull(i));
        return this;
    }

    public AgentStream cancellation(CancellationToken token) {
        cancellation = token;
        return this;
    }

    AgentStream parentToolCallId(String id) {
        parentToolCallId = id;
        return this;
    }

    AgentStream usage(UsageSink sink, String prefix) {
        usageSink = sink;
        sourcePrefix = prefix == null ? "" : prefix;
        return this;
    }

    AgentStream resumeFrom(SessionCheckpoint checkpoint) {
        resumeFrom = checkpoint;
        return this;
    }

    public AgentResponse complete() {
        return runner.apply(buildConfig());
    }

    public <T> AgentResponse.Structured<T> complete(Class<T> type) {
        return complete(TypeToken.of(type), Agent.OutputMode.AUTO);
    }

    public <T> AgentResponse.Structured<T> complete(Class<T> type, Agent.OutputMode mode) {
        return complete(TypeToken.of(type), mode);
    }

    public <T> AgentResponse.Structured<T> complete(TypeToken<T> type, Agent.OutputMode mode) {
        Objects.requireNonNull(type, "type");
        return StructuredOutput.execute(
                this, hasBaseTools.getAsBoolean(), type, mode == null ? Agent.OutputMode.AUTO : mode);
    }

    public CompletableFuture<AgentResponse> completeAsync() {
        Run.Config base = buildConfig();
        return runAsync(
                base.cancellation(),
                asyncCancel -> runner.apply(new Run.Config(
                        base.options(),
                        base.extraTools(),
                        base.extraInterceptors(),
                        base.eventListeners(),
                        asyncCancel,
                        base.parentToolCallId(),
                        base.usageSink(),
                        base.sourcePrefix(),
                        base.resumeFrom())));
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(Class<T> type) {
        return completeAsync(TypeToken.of(type), Agent.OutputMode.AUTO);
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(TypeToken<T> type, Agent.OutputMode mode) {
        Objects.requireNonNull(type, "type");
        Run.Config base = buildConfig();
        return runAsync(base.cancellation(), asyncCancel -> {
            AgentStream snapshot = new AgentStream(hasBaseTools, executor, runner);
            snapshot.eventListeners.addAll(base.eventListeners());
            snapshot.extraTools.addAll(base.extraTools());
            snapshot.extraInterceptors.addAll(base.extraInterceptors());
            snapshot.optionOverrides = base.options();
            snapshot.cancellation = asyncCancel;
            snapshot.parentToolCallId = base.parentToolCallId();
            snapshot.usageSink = base.usageSink();
            snapshot.sourcePrefix = base.sourcePrefix();
            snapshot.resumeFrom = base.resumeFrom();
            return snapshot.complete(type, mode);
        });
    }

    private <R> CompletableFuture<R> runAsync(CancellationToken parent, Function<CancellationToken, R> task) {
        CancellationToken asyncCancel = CancellationToken.linked(parent);
        CompletableFuture<R> future = new CompletableFuture<>();
        future.whenComplete((res, err) -> {
            if (future.isCancelled()) asyncCancel.cancel();
        });
        try {
            executor.execute(() -> {
                try (asyncCancel) {
                    future.complete(task.apply(asyncCancel));
                } catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException rejected) {
            asyncCancel.close();
            future.completeExceptionally(rejected);
        } catch (RuntimeException | Error failure) {
            asyncCancel.close();
            throw failure;
        }
        return future;
    }

    AgentResponse completeWith(Run.Config cfg) {
        return runner.apply(cfg);
    }

    Run.Config buildConfig() {
        return new Run.Config(
                optionOverrides,
                List.copyOf(extraTools),
                List.copyOf(extraInterceptors),
                List.copyOf(eventListeners),
                cancellation,
                parentToolCallId,
                usageSink,
                sourcePrefix,
                resumeFrom);
    }
}
