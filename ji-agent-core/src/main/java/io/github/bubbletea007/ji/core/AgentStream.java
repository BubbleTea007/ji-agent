package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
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
 * output.
 */
public final class AgentStream {
    private final BooleanSupplier hasBaseTools;
    private final Function<Run.Config, AgentResponse> runner;
    private AgentEvent.Listener sink = AgentEvent.Listener.NONE;
    private final List<AgentTool<?>> extraTools = new ArrayList<>();
    private final List<AgentInterceptor> extraInterceptors = new ArrayList<>();
    private ChatOptions optionOverrides;
    private CancellationToken cancellation;
    private String parentToolCallId;

    AgentStream(BooleanSupplier hasBaseTools, Function<Run.Config, AgentResponse> runner) {
        this.hasBaseTools = Objects.requireNonNull(hasBaseTools);
        this.runner = Objects.requireNonNull(runner);
    }

    public AgentStream onEvent(Consumer<AgentEvent> h) {
        sink = sink.andThen(Objects.requireNonNull(h));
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

    public AgentStream withOptions(ChatOptions opts) {
        optionOverrides = opts == null ? null : (optionOverrides == null ? opts : optionOverrides.merge(opts));
        return this;
    }

    public AgentStream withTools(AgentTool<?>... tools) {
        if (tools != null) for (var t : tools) extraTools.add(Objects.requireNonNull(t));
        return this;
    }

    public AgentStream withToolsFrom(Object target) {
        extraTools.addAll(AgentTools.from(target));
        return this;
    }

    public AgentStream withInterceptor(AgentInterceptor i) {
        extraInterceptors.add(Objects.requireNonNull(i));
        return this;
    }

    public AgentStream withCancellation(CancellationToken token) {
        cancellation = token;
        return this;
    }

    AgentStream withParentToolCallId(String id) {
        parentToolCallId = id;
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
        CancellationToken asyncCancel = CancellationToken.linked(base.cancellation());
        Run.Config asyncCfg = new Run.Config(
                base.options(),
                base.extraTools(),
                base.extraInterceptors(),
                base.events(),
                asyncCancel,
                base.parentToolCallId());
        CompletableFuture<AgentResponse> future = new CompletableFuture<>();
        future.whenComplete((res, err) -> {
            if (future.isCancelled()) asyncCancel.cancel();
        });
        Thread.ofVirtual().name("ji-agent-async").start(() -> {
            try (asyncCancel) {
                future.complete(runner.apply(asyncCfg));
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(Class<T> type) {
        return completeAsync(TypeToken.of(type), Agent.OutputMode.AUTO);
    }

    public <T> CompletableFuture<AgentResponse.Structured<T>> completeAsync(TypeToken<T> type, Agent.OutputMode mode) {
        Objects.requireNonNull(type, "type");
        Run.Config base = buildConfig();
        CancellationToken asyncCancel = CancellationToken.linked(base.cancellation());
        AgentStream snapshot = new AgentStream(hasBaseTools, runner);
        snapshot.sink = base.events();
        snapshot.extraTools.addAll(base.extraTools());
        snapshot.extraInterceptors.addAll(base.extraInterceptors());
        snapshot.optionOverrides = base.options();
        snapshot.cancellation = asyncCancel;
        snapshot.parentToolCallId = base.parentToolCallId();
        CompletableFuture<AgentResponse.Structured<T>> future = new CompletableFuture<>();
        future.whenComplete((res, err) -> {
            if (future.isCancelled()) asyncCancel.cancel();
        });
        Thread.ofVirtual().name("ji-agent-async").start(() -> {
            try (asyncCancel) {
                future.complete(snapshot.complete(type, mode));
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        });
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
                sink,
                cancellation,
                parentToolCallId);
    }
}
