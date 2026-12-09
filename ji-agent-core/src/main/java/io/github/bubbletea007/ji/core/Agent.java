package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ThinkingLevel;

/**
 * Immutable, thread-safe AI Agent blueprint safe for singleton injection across concurrent
 * requests.
 */
public record Agent(
        ChatModel model,
        String systemPrompt,
        List<AgentTool<?>> tools,
        List<AgentInterceptor> interceptors,
        AgentEvent.Listener events,
        ChatOptions options,
        ToolExecutionMode toolExecutionMode,
        int maxTurns,
        Duration runTimeout,
        long maxTotalTokens)
        implements AgentRunner {

    public static final int DEFAULT_MAX_TURNS = 50;

    public enum ToolExecutionMode {
        SEQUENTIAL,
        PARALLEL
    }

    public enum OutputMode {
        AUTO,
        NATIVE,
        FINAL_TOOL
    }

    public record SubagentInput(
            @Description("Task or question to delegate to the sub-agent.")
            String task) {}

    public Agent {
        Objects.requireNonNull(model, "model");
        if (maxTurns < 0) throw new IllegalArgumentException("maxTurns >= 0");
        if (maxTotalTokens < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        if (tools == null || tools.isEmpty()) {
            tools = List.of();
        } else {
            Map<String, AgentTool<?>> dedup = new LinkedHashMap<>();
            for (AgentTool<?> t : tools)
                dedup.put(Objects.requireNonNull(t, "tool").name(), t);
            tools = List.copyOf(dedup.values());
        }
        interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        events = AgentEvent.Listener.safe(events);
        options = options == null ? ChatOptions.defaults() : options;
        toolExecutionMode = toolExecutionMode == null ? ToolExecutionMode.PARALLEL : toolExecutionMode;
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
                () -> tools.stream().anyMatch(t -> t.metadata().exposure().isModelVisible()), config -> {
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
        return AgentTool.of(name, description, SubagentInput.class, (input, ctx) -> {
            AgentStream s =
                    stream(input.task()).withCancellation(ctx.cancellation()).withParentToolCallId(ctx.toolCallId());
            if (overrideOptions != null) s.withOptions(overrideOptions);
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

    /** Creates a mutable {@link Builder} pre-populated with all settings from this immutable {@link Agent}. */
    public Builder toBuilder() {
        Builder b = new Builder(model)
                .systemPrompt(systemPrompt)
                .tools(tools)
                .interceptors(interceptors)
                .options(options)
                .toolExecutionMode(toolExecutionMode)
                .maxTurns(maxTurns)
                .runTimeout(runTimeout)
                .maxTotalTokens(maxTotalTokens);
        if (events != AgentEvent.Listener.NONE) b.onEvent(events);
        return b;
    }

    public static final class Builder {
        private ChatModel model;
        private String systemPrompt = "";
        private final Map<String, AgentTool<?>> tools = new LinkedHashMap<>();
        private final List<AgentInterceptor> interceptors = new ArrayList<>();
        private AgentEvent.Listener events = AgentEvent.Listener.NONE;
        private ChatOptions options = ChatOptions.defaults();
        private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
        private int maxTurns = DEFAULT_MAX_TURNS;
        private Duration runTimeout;
        private long maxTotalTokens;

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

        /** Appends a section to the current system prompt (separated by a blank line if non-empty). */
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

        /** Registers a global fault-isolated {@link AgentEvent} listener applied to every run and session. */
        public Builder onEvent(Consumer<AgentEvent> listener) {
            events = events.andThen(Objects.requireNonNull(listener, "listener"));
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

        public Builder runTimeout(Duration v) {
            runTimeout = v;
            return this;
        }

        public Builder maxTotalTokens(long v) {
            if (v < 0) throw new IllegalArgumentException("maxTotalTokens >= 0");
            maxTotalTokens = v;
            return this;
        }

        public Agent build() {
            return new Agent(
                    model,
                    systemPrompt,
                    List.copyOf(tools.values()),
                    interceptors,
                    events,
                    options,
                    toolExecutionMode,
                    maxTurns,
                    runTimeout,
                    maxTotalTokens);
        }
    }
}
