package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    private final Map<RunContext.Key<?>, Object> initialContext = new LinkedHashMap<>();
    private ChatOptions optionOverrides;
    private RunPolicy policyOverride;
    private CancellationToken cancellation;
    private String parentToolCallId;
    private UsageReporter usageReporter;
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

    /** Overrides the agent's {@link RunPolicy} for this single run (locked across handoffs). */
    public AgentStream policy(RunPolicy policy) {
        policyOverride = policy;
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

    /** Seeds a typed attribute into this run's {@link RunContext} (propagated to tools and nested runs). */
    public <T> AgentStream context(RunContext.Key<T> key, T value) {
        Objects.requireNonNull(key, "key");
        if (value == null) initialContext.remove(key);
        else initialContext.put(key, value);
        return this;
    }

    /** Copies all {@link RunContext.Key#inheritable()} attributes from {@code parent} into this run's initial context. */
    public AgentStream inheritContext(RunContext parent) {
        if (parent != null) initialContext.putAll(parent.inheritableSnapshot());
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

    /**
     * Reports every usage record produced by this run to {@code reporter} as it is recorded.
     * {@code sourcePrefix} is the single-layer segment relative to the receiving run (for example
     * {@code tool:delegate}); the core applies {@code model -> prefix} and
     * {@code other -> prefix + "/" + source} before forwarding.
     */
    public AgentStream usage(UsageReporter reporter, String sourcePrefix) {
        this.usageReporter = reporter;
        this.sourcePrefix = sourcePrefix == null ? "" : sourcePrefix;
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
                buildConfig(), runner, hasBaseTools.getAsBoolean(), type, mode == null ? Agent.OutputMode.AUTO : mode);
    }

    public CompletableFuture<AgentResponse> completeAsync() {
        Run.Config base = buildConfig();
        return runAsync(base.cancellation(), asyncCancel -> runner.apply(base.withCancellation(asyncCancel)));
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(Class<T> type) {
        return completeAsync(TypeToken.of(type), Agent.OutputMode.AUTO);
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(TypeToken<T> type, Agent.OutputMode mode) {
        Objects.requireNonNull(type, "type");
        Run.Config base = buildConfig();
        Agent.OutputMode effectiveMode = mode == null ? Agent.OutputMode.AUTO : mode;
        return runAsync(
                base.cancellation(),
                asyncCancel -> StructuredOutput.execute(
                        base.withCancellation(asyncCancel), runner, hasBaseTools.getAsBoolean(), type, effectiveMode));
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

    Run.Config buildConfig() {
        return new Run.Config(
                optionOverrides,
                policyOverride,
                List.copyOf(extraTools),
                List.copyOf(extraInterceptors),
                List.copyOf(eventListeners),
                Map.copyOf(initialContext),
                cancellation,
                parentToolCallId,
                usageReporter,
                sourcePrefix,
                resumeFrom);
    }
}
