package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.ThinkingLevel;

/**
 * Immutable, thread-safe AI Agent blueprint safe for singleton injection across concurrent
 * requests.
 */
public final class Agent implements AgentRunner {

    public static final int DEFAULT_MAX_TURNS = 50;
    static final Executor DEFAULT_EXECUTOR =
            command -> Thread.ofVirtual().name("ji-agent-worker").start(command);
    static final Consumer<Throwable> NOOP_ERROR_HANDLER = ignored -> {};

    public enum ToolExecutionMode {
        SEQUENTIAL,
        PARALLEL
    }

    public enum OutputMode {
        AUTO,
        NATIVE,
        FINAL_TOOL
    }

    private static final Schema SUBAGENT_SCHEMA = Schema.object()
            .required("task", Schema.string("Task or question to delegate to the sub-agent."))
            .build();

    public record SubagentInput(
            @Description("Task or question to delegate to the sub-agent.")
            String task) {}

    private final ChatModel model;
    private final String systemPrompt;
    private final List<AgentTool<?>> tools;
    private final List<AgentInterceptor> interceptors;
    private final AgentEvent.Listener events;
    private final ChatOptions options;
    private final ToolExecutionMode toolExecutionMode;
    private final int maxTurns;
    private final int maxHandoffs;
    private final Duration runTimeout;
    private final long maxTotalTokens;
    private final Executor executor;
    private final Consumer<Throwable> errorHandler;

    private Agent(
            ChatModel model,
            String systemPrompt,
            List<AgentTool<?>> tools,
            List<AgentInterceptor> interceptors,
            AgentEvent.Listener events,
            ChatOptions options,
            ToolExecutionMode toolExecutionMode,
            int maxTurns,
            int maxHandoffs,
            Duration runTimeout,
            long maxTotalTokens,
            Executor executor,
            Consumer<Throwable> errorHandler) {
        this.model = Objects.requireNonNull(model, "model");
        if (maxTurns < 0) throw new IllegalArgumentException("maxTurns >= 0");
        if (maxHandoffs < 0) throw new IllegalArgumentException("maxHandoffs >= 0");
        if (maxTotalTokens < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        if (tools == null || tools.isEmpty()) {
            this.tools = List.of();
        } else {
            Map<String, AgentTool<?>> dedup = new LinkedHashMap<>();
            for (AgentTool<?> t : tools)
                dedup.put(Objects.requireNonNull(t, "tool").name(), t);
            this.tools = List.copyOf(dedup.values());
        }
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        this.errorHandler = errorHandler == null ? NOOP_ERROR_HANDLER : errorHandler;
        this.events = AgentEvent.Listener.safe(events, this.errorHandler);
        this.options = options == null ? ChatOptions.defaults() : options;
        this.toolExecutionMode = toolExecutionMode == null ? ToolExecutionMode.PARALLEL : toolExecutionMode;
        this.maxTurns = maxTurns;
        this.maxHandoffs = maxHandoffs;
        this.runTimeout = runTimeout;
        this.maxTotalTokens = maxTotalTokens;
        this.executor = executor == null ? DEFAULT_EXECUTOR : executor;
    }

    public ChatModel model() {
        return model;
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public List<AgentTool<?>> tools() {
        return tools;
    }

    public List<AgentInterceptor> interceptors() {
        return interceptors;
    }

    public AgentEvent.Listener events() {
        return events;
    }

    public ChatOptions options() {
        return options;
    }

    public ToolExecutionMode toolExecutionMode() {
        return toolExecutionMode;
    }

    public int maxTurns() {
        return maxTurns;
    }

    public int maxHandoffs() {
        return maxHandoffs;
    }

    public Duration runTimeout() {
        return runTimeout;
    }

    public long maxTotalTokens() {
        return maxTotalTokens;
    }

    /** Returns the executor used for async runs, parallel/eager tool batches, and parallel input guards. */
    public Executor executor() {
        return executor;
    }

    /** Returns the diagnostic callback invoked when isolated observers or fallback hooks throw. */
    public Consumer<Throwable> errorHandler() {
        return errorHandler;
    }

    void reportError(Throwable error) {
        if (error == null || errorHandler == NOOP_ERROR_HANDLER) return;
        try {
            errorHandler.accept(error);
        } catch (RuntimeException ignored) {
            // Diagnostic hooks must never alter control flow.
        }
    }

    public static Agent of(ChatModel model) {
        return builder(model).build();
    }

    public static Agent of(ChatModel model, String systemPrompt) {
        return builder(model).systemPrompt(systemPrompt).build();
    }

    public static Builder builder(ChatModel model) {
        return new Builder(model);
    }

    @Override
    public AgentStream stream(List<Message> messages) {
        List<Message> snap = List.copyOf(Objects.requireNonNull(messages, "messages"));
        return new AgentStream(
                () -> tools.stream().anyMatch(t -> t.metadata().exposure().isModelVisible()), executor, config -> {
                    try (AgentSession transientSession =
                            newSession(UUID.randomUUID().toString())) {
                        return transientSession.runWithConfig(config, snap, false);
                    }
                });
    }

    /** Exposes this agent as a composable {@link AgentTool} with cancellation, usage roll-up, and nested call id. */
    public AgentTool<SubagentInput> asTool(String name, String description) {
        return asTool(name, description, null);
    }

    public AgentTool<SubagentInput> asTool(String name, String description, ChatOptions overrideOptions) {
        return AgentTool.of(
                name,
                description,
                SUBAGENT_SCHEMA,
                args -> new SubagentInput(args != null && args.get("task") instanceof String s ? s : ""),
                (input, ctx) -> {
                    AgentStream s = stream(input.task())
                            .cancellation(ctx.cancellation())
                            .parentToolCallId(ctx.toolCallId());
                    if (overrideOptions != null) s.options(overrideOptions);
                    AgentResponse res = s.complete();
                    if (res.isError()) {
                        String msg = res.errorMessage().orElse("Subagent failed");
                        return ToolResult.error(msg).withUsage(res.usage()).withDetails(res);
                    }
                    return ToolResult.text(res.text()).withUsage(res.usage()).withDetails(res);
                });
    }

    public AgentSession newSession() {
        return newSession(UUID.randomUUID().toString(), List.of());
    }

    public AgentSession newSession(String id) {
        return newSession(id, List.of());
    }

    public AgentSession newSession(String id, List<Message> initial) {
        return newSession(id, AgentSession.History.inMemory(initial), SessionState.fromAgent(this));
    }

    public AgentSession newSession(String id, AgentSession.History history) {
        return newSession(id, history, SessionState.fromAgent(this));
    }

    public AgentSession newSession(String id, AgentSession.History history, SessionState initialState) {
        return new AgentSession(this, id, history, initialState);
    }

    public Builder toBuilder() {
        Builder b = new Builder(model)
                .systemPrompt(systemPrompt)
                .tools(tools)
                .interceptors(interceptors)
                .options(options)
                .toolExecutionMode(toolExecutionMode)
                .maxTurns(maxTurns)
                .maxHandoffs(maxHandoffs)
                .runTimeout(runTimeout)
                .maxTotalTokens(maxTotalTokens)
                .executor(executor);
        if (errorHandler != NOOP_ERROR_HANDLER) b.onError(errorHandler);
        if (events != AgentEvent.Listener.NONE) b.onEvent(events);
        return b;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Agent other)) return false;
        return maxTurns == other.maxTurns
                && maxHandoffs == other.maxHandoffs
                && maxTotalTokens == other.maxTotalTokens
                && Objects.equals(model, other.model)
                && Objects.equals(systemPrompt, other.systemPrompt)
                && Objects.equals(tools, other.tools)
                && Objects.equals(interceptors, other.interceptors)
                && Objects.equals(events, other.events)
                && Objects.equals(options, other.options)
                && toolExecutionMode == other.toolExecutionMode
                && Objects.equals(runTimeout, other.runTimeout)
                && Objects.equals(executor, other.executor)
                && Objects.equals(errorHandler, other.errorHandler);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                model,
                systemPrompt,
                tools,
                interceptors,
                events,
                options,
                toolExecutionMode,
                maxTurns,
                maxHandoffs,
                runTimeout,
                maxTotalTokens,
                executor,
                errorHandler);
    }

    @Override
    public String toString() {
        return "Agent[model=" + model.info().id() + ", tools=" + tools.size() + ", maxTurns=" + maxTurns + "]";
    }

    public static final class Builder {
        private ChatModel model;
        private String systemPrompt = "";
        private final Map<String, AgentTool<?>> tools = new LinkedHashMap<>();
        private final List<AgentInterceptor> interceptors = new ArrayList<>();
        private final List<Consumer<AgentEvent>> eventListeners = new ArrayList<>();
        private ChatOptions options = ChatOptions.defaults();
        private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
        private int maxTurns = DEFAULT_MAX_TURNS;
        private int maxHandoffs = Handoff.DEFAULT_MAX_HANDOFFS;
        private Duration runTimeout;
        private long maxTotalTokens;
        private Executor executor;
        private Consumer<Throwable> errorHandler;

        private Builder(ChatModel model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        public Builder model(ChatModel value) {
            this.model = Objects.requireNonNull(value, "model");
            return this;
        }

        public Builder systemPrompt(String v) {
            systemPrompt = v == null ? "" : v;
            return this;
        }

        public Builder appendSystemPrompt(String section) {
            if (section == null || section.isBlank()) return this;
            systemPrompt = systemPrompt.isBlank() ? section : systemPrompt + "\n\n" + section;
            return this;
        }

        public Builder tool(AgentTool<?> t) {
            tools.put(Objects.requireNonNull(t, "tool").name(), t);
            return this;
        }

        public Builder removeTool(String name) {
            if (name != null) tools.remove(name);
            return this;
        }

        public Builder tools(AgentTool<?>... vals) {
            if (vals != null) for (var t : vals) tool(t);
            return this;
        }

        public Builder tools(Collection<? extends AgentTool<?>> vals) {
            if (vals != null) vals.forEach(this::tool);
            return this;
        }

        public Builder toolsFrom(Object target) {
            return tools(AgentTools.from(target));
        }

        public Builder interceptor(AgentInterceptor i) {
            interceptors.add(Objects.requireNonNull(i, "interceptor"));
            return this;
        }

        public Builder interceptors(Collection<? extends AgentInterceptor> vals) {
            if (vals != null) vals.forEach(this::interceptor);
            return this;
        }

        /**
         * Registers a blueprint-level {@link AgentEvent} listener notified while this {@link Agent}
         * is the active agent on a session. To observe events uninterrupted across peer-to-peer
         * {@link Handoff} transfers, subscribe on {@link AgentSession#subscribe} or
         * {@link AgentStream#onEvent} instead.
         */
        public Builder onEvent(Consumer<AgentEvent> listener) {
            eventListeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public Builder plugin(AgentPlugin p) {
            Objects.requireNonNull(p, "plugin").configure(this);
            return this;
        }

        public Builder plugins(Collection<? extends AgentPlugin> vals) {
            if (vals != null) vals.forEach(this::plugin);
            return this;
        }

        public Builder options(ChatOptions v) {
            options = v == null ? ChatOptions.defaults() : v;
            return this;
        }

        public Builder thinkingLevel(ThinkingLevel l) {
            options = options.toBuilder().thinkingLevel(l).build();
            return this;
        }

        public Builder toolChoice(ChatOptions.ToolChoice c) {
            options = options.toBuilder().toolChoice(c).build();
            return this;
        }

        public Builder toolExecutionMode(ToolExecutionMode m) {
            toolExecutionMode = Objects.requireNonNull(m, "mode");
            return this;
        }

        public Builder maxTurns(int v) {
            if (v < 0) throw new IllegalArgumentException("maxTurns >= 0");
            maxTurns = v;
            return this;
        }

        public Builder maxHandoffs(int v) {
            if (v < 0) throw new IllegalArgumentException("maxHandoffs >= 0");
            maxHandoffs = v;
            return this;
        }

        public Builder runTimeout(Duration v) {
            runTimeout = v;
            return this;
        }

        public Builder maxTotalTokens(long v) {
            if (v < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
            maxTotalTokens = v;
            return this;
        }

        /**
         * Injects the {@link Executor} used for {@link AgentStream#completeAsync()}, parallel and
         * eager tool execution, and parallel input guards (defaults to virtual-thread per task).
         * Supplying a context-propagating {@code TaskExecutor} preserves MDC, SecurityContext, and
         * tracing context across worker threads.
         */
        public Builder executor(Executor value) {
            executor = value;
            return this;
        }

        /**
         * Registers a zero-dependency diagnostic callback invoked when isolated event listeners or
         * best-effort fallback hooks (such as tool output offloading) catch a non-fatal error.
         */
        public Builder onError(Consumer<Throwable> handler) {
            Objects.requireNonNull(handler, "handler");
            Consumer<Throwable> prev = this.errorHandler;
            this.errorHandler = prev == null
                    ? handler
                    : err -> {
                        try {
                            prev.accept(err);
                        } catch (RuntimeException ignored) {
                        }
                        handler.accept(err);
                    };
            return this;
        }

        public Agent build() {
            Consumer<Throwable> errHandler = errorHandler == null ? NOOP_ERROR_HANDLER : errorHandler;
            AgentEvent.Listener composed = AgentEvent.Listener.NONE;
            for (Consumer<AgentEvent> listener : eventListeners) {
                composed = composed.andThen(AgentEvent.Listener.safe(listener, errHandler));
            }
            return new Agent(
                    model,
                    systemPrompt,
                    List.copyOf(tools.values()),
                    interceptors,
                    composed,
                    options,
                    toolExecutionMode,
                    maxTurns,
                    maxHandoffs,
                    runTimeout,
                    maxTotalTokens,
                    executor,
                    errHandler);
        }
    }
}
