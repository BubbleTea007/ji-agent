package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Composable, stack-scoped lifecycle interceptor for an {@link Agent}.
 *
 * <p>Models execution as four symmetric around-interception stages—
 * {@link #interceptRun} → {@link #interceptTurn} → {@link #interceptModel} → {@link #interceptTool}—
 * backed by the shared {@link Chain} primitive and per-run {@link RunContext}.
 */
public interface AgentInterceptor {

    /** Lifecycle stages that an {@link AgentInterceptor} participates in. */
    enum Stage {
        RUN,
        TURN,
        MODEL,
        TOOL
    }

    default AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        return next.proceed(call);
    }

    default TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
        return next.proceed(call);
    }

    default Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        return next.proceed(call);
    }

    default ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        return next.proceed(call);
    }

    /**
     * Declares which lifecycle {@link Stage}s this interceptor participates in (conservative default:
     * all stages). Omitting {@link Stage#TOOL} lets {@link Agent} keep eager parallel tool
     * preflight enabled without reflection.
     */
    default EnumSet<Stage> stages() {
        return EnumSet.allOf(Stage.class);
    }

    /** Composes this interceptor before {@code after} across all four lifecycle stages. */
    default AgentInterceptor andThen(AgentInterceptor after) {
        Objects.requireNonNull(after, "after");
        return Run.compose(this, after);
    }

    static AgentInterceptor aroundRun(BiFunction<RunCall, Chain<RunCall, AgentResponse>, AgentResponse> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
            @Override
            public EnumSet<Stage> stages() {
                return EnumSet.of(Stage.RUN);
            }

            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return fn.apply(call, next);
            }
        };
    }

    static AgentInterceptor aroundTurn(BiFunction<TurnCall, Chain<TurnCall, TurnOutcome>, TurnOutcome> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
            @Override
            public EnumSet<Stage> stages() {
                return EnumSet.of(Stage.TURN);
            }

            @Override
            public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
                return fn.apply(call, next);
            }
        };
    }

    static AgentInterceptor aroundModel(
            BiFunction<ModelCall, Chain<ModelCall, Message.Assistant>, Message.Assistant> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
            @Override
            public EnumSet<Stage> stages() {
                return EnumSet.of(Stage.MODEL);
            }

            @Override
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                return fn.apply(call, next);
            }
        };
    }

    static AgentInterceptor aroundTool(BiFunction<ToolCall, Chain<ToolCall, ToolResult>, ToolResult> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
            @Override
            public EnumSet<Stage> stages() {
                return EnumSet.of(Stage.TOOL);
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                return fn.apply(call, next);
            }
        };
    }

    static AgentInterceptor beforeRun(UnaryOperator<RunCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundRun((call, next) -> next.proceed(Objects.requireNonNullElse(transform.apply(call), call)));
    }

    static AgentInterceptor afterRun(BiFunction<RunCall, AgentResponse, AgentResponse> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundRun((call, next) -> {
            AgentResponse r = next.proceed(call);
            return Objects.requireNonNullElse(handler.apply(call, r), r);
        });
    }

    static AgentInterceptor beforeTurn(UnaryOperator<TurnCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundTurn((call, next) -> next.proceed(Objects.requireNonNullElse(transform.apply(call), call)));
    }

    static AgentInterceptor afterTurn(UnaryOperator<TurnOutcome> handler) {
        Objects.requireNonNull(handler, "handler");
        return afterTurn((call, outcome) -> handler.apply(outcome));
    }

    static AgentInterceptor afterTurn(BiFunction<TurnCall, TurnOutcome, TurnOutcome> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundTurn((call, next) -> {
            TurnOutcome o = next.proceed(call);
            return Objects.requireNonNullElse(handler.apply(call, o), o);
        });
    }

    static AgentInterceptor beforeModel(UnaryOperator<ModelCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundModel((call, next) -> next.proceed(Objects.requireNonNullElse(transform.apply(call), call)));
    }

    static AgentInterceptor afterModel(BiFunction<ModelCall, Message.Assistant, Message.Assistant> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundModel((call, next) -> {
            Message.Assistant r = next.proceed(call);
            return Objects.requireNonNullElse(handler.apply(call, r), r);
        });
    }

    static AgentInterceptor beforeTool(UnaryOperator<ToolCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundTool((call, next) -> next.proceed(Objects.requireNonNullElse(transform.apply(call), call)));
    }

    /** Short-circuits tool execution when {@code guard} returns a non-null {@link ToolResult}. */
    static AgentInterceptor guardTool(Function<ToolCall, ToolResult> guard) {
        Objects.requireNonNull(guard, "guard");
        return aroundTool((call, next) -> {
            ToolResult shortCircuit = guard.apply(call);
            return shortCircuit != null ? shortCircuit : next.proceed(call);
        });
    }

    static AgentInterceptor afterTool(BiFunction<ToolCall, ToolResult, ToolResult> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundTool((call, next) -> {
            ToolResult r = next.proceed(call);
            return Objects.requireNonNullElse(transform.apply(call, r), r);
        });
    }

    final class RunCall {
        private final String sessionId;
        private final Agent agent;
        private final List<Message> inputMessages;
        private final String systemPrompt;
        private final List<Message> injectedMessages;
        private final CancellationToken cancellation;
        private final RunContext context;

        RunCall(
                String sessionId,
                Agent agent,
                List<Message> inputMessages,
                String systemPrompt,
                List<Message> injectedMessages,
                CancellationToken cancellation,
                RunContext context) {
            this.sessionId = sessionId;
            this.agent = Objects.requireNonNull(agent, "agent");
            this.inputMessages = inputMessages == null ? List.of() : List.copyOf(inputMessages);
            this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
            this.injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.context = context == null ? new RunContext() : context;
        }

        public String sessionId() {
            return sessionId;
        }

        public Agent agent() {
            return agent;
        }

        public List<Message> inputMessages() {
            return inputMessages;
        }

        public String systemPrompt() {
            return systemPrompt;
        }

        public List<Message> injectedMessages() {
            return injectedMessages;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public RunContext context() {
            return context;
        }

        public RunCall withInputMessages(List<Message> updated) {
            return new RunCall(sessionId, agent, updated, systemPrompt, injectedMessages, cancellation, context);
        }

        public RunCall withSystemPrompt(String updated) {
            return new RunCall(sessionId, agent, inputMessages, updated, injectedMessages, cancellation, context);
        }

        public RunCall appendSystemPrompt(String section) {
            if (section == null || section.isBlank()) return this;
            return withSystemPrompt(systemPrompt.isBlank() ? section : systemPrompt + "\n\n" + section);
        }

        public RunCall injectContext(Message... extra) {
            return extra == null || extra.length == 0
                    ? this
                    : new RunCall(
                            sessionId,
                            agent,
                            inputMessages,
                            systemPrompt,
                            append(injectedMessages, extra),
                            cancellation,
                            context);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RunCall other)) return false;
            return Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(agent, other.agent)
                    && Objects.equals(inputMessages, other.inputMessages)
                    && Objects.equals(systemPrompt, other.systemPrompt)
                    && Objects.equals(injectedMessages, other.injectedMessages)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(context, other.context);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, agent, inputMessages, systemPrompt, injectedMessages, cancellation, context);
        }

        @Override
        public String toString() {
            return "RunCall[sessionId=" + sessionId + ", agent=" + agent + ", inputMessages=" + inputMessages
                    + ", systemPrompt=" + systemPrompt + ", injectedMessages=" + injectedMessages + ", cancellation="
                    + cancellation + ", context=" + context + "]";
        }
    }

    final class TurnCall {
        private final String sessionId;
        private final int turn;
        private final SessionState state;
        private final List<Message> pendingMessages;
        private final Optional<TurnOutcome> previousTurn;
        private final CancellationToken cancellation;
        private final RunContext context;

        TurnCall(
                String sessionId,
                int turn,
                SessionState state,
                List<Message> pendingMessages,
                Optional<TurnOutcome> previousTurn,
                CancellationToken cancellation,
                RunContext context) {
            this.sessionId = sessionId;
            this.turn = turn;
            this.state = Objects.requireNonNull(state, "state");
            this.pendingMessages = pendingMessages == null ? List.of() : List.copyOf(pendingMessages);
            this.previousTurn = previousTurn == null ? Optional.empty() : previousTurn;
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.context = context == null ? new RunContext() : context;
        }

        public String sessionId() {
            return sessionId;
        }

        public int turn() {
            return turn;
        }

        public SessionState state() {
            return state;
        }

        public List<Message> pendingMessages() {
            return pendingMessages;
        }

        public Optional<TurnOutcome> previousTurn() {
            return previousTurn;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public RunContext context() {
            return context;
        }

        public TurnCall withState(SessionState updated) {
            return new TurnCall(
                    sessionId,
                    turn,
                    Objects.requireNonNull(updated, "updated"),
                    pendingMessages,
                    previousTurn,
                    cancellation,
                    context);
        }

        public TurnCall withState(UnaryOperator<SessionState> transform) {
            return withState(Objects.requireNonNull(transform, "transform").apply(state));
        }

        public TurnCall withPendingMessages(List<Message> updated) {
            return new TurnCall(sessionId, turn, state, updated, previousTurn, cancellation, context);
        }

        public TurnCall injectMessages(Message... extra) {
            return extra == null || extra.length == 0 ? this : withPendingMessages(append(pendingMessages, extra));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TurnCall other)) return false;
            return turn == other.turn
                    && Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(state, other.state)
                    && Objects.equals(pendingMessages, other.pendingMessages)
                    && Objects.equals(previousTurn, other.previousTurn)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(context, other.context);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, turn, state, pendingMessages, previousTurn, cancellation, context);
        }

        @Override
        public String toString() {
            return "TurnCall[sessionId=" + sessionId + ", turn=" + turn + ", state=" + state + ", pendingMessages="
                    + pendingMessages + ", previousTurn=" + previousTurn + ", cancellation=" + cancellation
                    + ", context=" + context + "]";
        }
    }

    final class TurnOutcome {

        public enum Action {
            DEFAULT,
            CONTINUE,
            END
        }

        private final String sessionId;
        private final int turn;
        private final Message.Assistant assistant;
        private final List<Message.ToolResult> toolResults;
        private final List<Message> history;
        private final Usage cumulativeUsage;
        private final CancellationToken cancellation;
        private final RunContext context;
        private final Action action;
        private final List<Message> followUpMessages;

        TurnOutcome(
                String sessionId,
                int turn,
                Message.Assistant assistant,
                List<Message.ToolResult> toolResults,
                List<Message> history,
                Usage cumulativeUsage,
                CancellationToken cancellation,
                RunContext context,
                Action action,
                List<Message> followUpMessages) {
            this.sessionId = sessionId;
            this.turn = turn;
            this.assistant = assistant;
            this.toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
            this.history = history == null ? List.of() : List.copyOf(history);
            this.cumulativeUsage = cumulativeUsage == null ? Usage.ZERO : cumulativeUsage;
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.context = context == null ? new RunContext() : context;
            this.action = action == null ? Action.DEFAULT : action;
            this.followUpMessages = followUpMessages == null ? List.of() : List.copyOf(followUpMessages);
        }

        public String sessionId() {
            return sessionId;
        }

        public int turn() {
            return turn;
        }

        public Message.Assistant assistant() {
            return assistant;
        }

        public List<Message.ToolResult> toolResults() {
            return toolResults;
        }

        public List<Message> history() {
            return history;
        }

        public Usage cumulativeUsage() {
            return cumulativeUsage;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public RunContext context() {
            return context;
        }

        public Action action() {
            return action;
        }

        public List<Message> followUpMessages() {
            return followUpMessages;
        }

        public TurnOutcome withAction(Action nextAction, List<Message> nextFollowUps) {
            return new TurnOutcome(
                    sessionId,
                    turn,
                    assistant,
                    toolResults,
                    history,
                    cumulativeUsage,
                    cancellation,
                    context,
                    nextAction,
                    nextFollowUps);
        }

        public TurnOutcome end() {
            return withAction(Action.END, List.of());
        }

        public TurnOutcome continueTurn() {
            return withAction(Action.CONTINUE, List.of());
        }

        public TurnOutcome continueWith(String feedbackPrompt) {
            return withAction(Action.CONTINUE, List.of(Message.user(feedbackPrompt)));
        }

        public TurnOutcome continueWith(Message... messages) {
            return withAction(Action.CONTINUE, List.of(messages));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TurnOutcome other)) return false;
            return turn == other.turn
                    && Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(assistant, other.assistant)
                    && Objects.equals(toolResults, other.toolResults)
                    && Objects.equals(history, other.history)
                    && Objects.equals(cumulativeUsage, other.cumulativeUsage)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(context, other.context)
                    && action == other.action
                    && Objects.equals(followUpMessages, other.followUpMessages);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    sessionId,
                    turn,
                    assistant,
                    toolResults,
                    history,
                    cumulativeUsage,
                    cancellation,
                    context,
                    action,
                    followUpMessages);
        }

        @Override
        public String toString() {
            return "TurnOutcome[sessionId=" + sessionId + ", turn=" + turn + ", assistant=" + assistant
                    + ", toolResults=" + toolResults + ", action=" + action + "]";
        }
    }

    final class ModelCall {
        record CompactionBinding(
                Supplier<List<Message>> persistedHistory,
                BiFunction<Compaction.Request, Supplier<Compaction>, Optional<List<Message>>> dispatch) {}

        static final RunContext.Key<CompactionBinding> COMPACTION_BINDING_KEY =
                RunContext.Key.of("ji.internal.compactionBinding");

        private final String sessionId;
        private final int turn;
        private final ChatModel model;
        private final ChatModel.Request request;
        private final List<AgentTool<?>> tools;
        private final CancellationToken cancellation;
        private final RunContext context;

        ModelCall(
                String sessionId,
                int turn,
                ChatModel model,
                ChatModel.Request request,
                List<AgentTool<?>> tools,
                CancellationToken cancellation,
                RunContext context) {
            this.sessionId = sessionId;
            this.turn = turn;
            this.model = Objects.requireNonNull(model, "model");
            this.request = Objects.requireNonNull(request, "request");
            this.tools = tools == null ? List.of() : List.copyOf(tools);
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.context = context == null ? new RunContext() : context;
        }

        public String sessionId() {
            return sessionId;
        }

        public int turn() {
            return turn;
        }

        public ChatModel model() {
            return model;
        }

        public ChatModel.Request request() {
            return request;
        }

        public List<AgentTool<?>> tools() {
            return tools;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public RunContext context() {
            return context;
        }

        public ModelCall withModel(ChatModel other) {
            Objects.requireNonNull(other, "other");
            return new ModelCall(
                    sessionId,
                    turn,
                    other,
                    new ChatModel.Request(other.info(), request.prompt(), request.options(), sessionId),
                    tools,
                    cancellation,
                    context);
        }

        public ModelCall withRequest(ChatModel.Request updated) {
            return new ModelCall(
                    sessionId, turn, model, Objects.requireNonNull(updated, "updated"), tools, cancellation, context);
        }

        /** Replaces tools active for this turn (both declared to the model and executable). */
        public ModelCall withTools(Collection<? extends AgentTool<?>> updatedTools) {
            Objects.requireNonNull(updatedTools, "updatedTools");
            Map<String, AgentTool<?>> merged = new LinkedHashMap<>();
            for (AgentTool<?> t : updatedTools)
                merged.put(Objects.requireNonNull(t, "tool").name(), t);
            List<AgentTool<?>> nextTools = List.copyOf(merged.values());
            return new ModelCall(
                    sessionId,
                    turn,
                    model,
                    request.withPrompt(request.prompt().withTools(AgentTool.declarations(nextTools))),
                    nextTools,
                    cancellation,
                    context);
        }

        public ModelCall withTool(AgentTool<?> tool) {
            Objects.requireNonNull(tool, "tool");
            List<AgentTool<?>> combined = new ArrayList<>(tools.size() + 1);
            combined.addAll(tools);
            combined.add(tool);
            return withTools(combined);
        }

        public ModelCall compact(Compaction compaction) {
            Objects.requireNonNull(compaction, "compaction");
            return compact(Compaction.Request.manual(cancellation), ignored -> compaction);
        }

        /**
         * Triggers compaction with a lazy {@code summarizer} evaluated only if no
         * {@code SessionInterceptor} vetoes or overrides it, computing indices against the true
         * persisted history.
         */
        public ModelCall compact(Compaction.Request compactionRequest, Function<List<Message>, Compaction> summarizer) {
            Objects.requireNonNull(compactionRequest, "compactionRequest");
            Objects.requireNonNull(summarizer, "summarizer");
            CompactionBinding compactionBinding = context.get(COMPACTION_BINDING_KEY);
            if (compactionBinding == null) {
                List<Message> base = request.prompt().messages();
                Compaction c = summarizer.apply(base);
                return c == null
                        ? this
                        : withRequest(request.withPrompt(request.prompt().withMessages(c.applyTo(base))));
            }
            return compactionBinding
                    .dispatch()
                    .apply(
                            compactionRequest,
                            () -> summarizer.apply(
                                    compactionBinding.persistedHistory().get()))
                    .map(msgs -> withRequest(request.withPrompt(request.prompt().withMessages(msgs))))
                    .orElse(this);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ModelCall other)) return false;
            return turn == other.turn
                    && Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(model, other.model)
                    && Objects.equals(request, other.request)
                    && Objects.equals(tools, other.tools)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(context, other.context);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, turn, model, request, tools, cancellation, context);
        }

        @Override
        public String toString() {
            return "ModelCall[sessionId=" + sessionId + ", turn=" + turn + ", model=" + model + ", request=" + request
                    + ", tools=" + tools + ", cancellation=" + cancellation + ", context=" + context + "]";
        }
    }

    final class ToolCall {
        private final String sessionId;
        private final int turn;
        private final String parentToolCallId;
        private final Content.ToolCall toolCall;
        private final AgentTool<?> tool;
        private final Map<String, Object> arguments;
        private final CancellationToken cancellation;
        private final RunContext context;

        /** Convenience factory for interceptor unit tests and synthetic tool calls. */
        public static ToolCall of(String sessionId, int turn, Content.ToolCall toolCall) {
            return new ToolCall(sessionId, turn, null, toolCall, null, Map.of(), null, new RunContext());
        }

        ToolCall(
                String sessionId,
                int turn,
                String parentToolCallId,
                Content.ToolCall toolCall,
                AgentTool<?> tool,
                Map<String, Object> arguments,
                CancellationToken cancellation,
                RunContext context) {
            this.sessionId = sessionId;
            this.turn = turn;
            this.parentToolCallId = parentToolCallId;
            this.toolCall = Objects.requireNonNull(toolCall, "toolCall");
            this.tool = tool;
            this.arguments = JsonCodec.immutableMap(arguments);
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.context = context == null ? new RunContext() : context;
        }

        public String sessionId() {
            return sessionId;
        }

        public int turn() {
            return turn;
        }

        public String parentToolCallId() {
            return parentToolCallId;
        }

        public Content.ToolCall toolCall() {
            return toolCall;
        }

        public AgentTool<?> tool() {
            return tool;
        }

        public Map<String, Object> arguments() {
            return arguments;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public RunContext context() {
            return context;
        }

        public ToolCall withArguments(Map<String, Object> updated) {
            return new ToolCall(sessionId, turn, parentToolCallId, toolCall, tool, updated, cancellation, context);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ToolCall other)) return false;
            return turn == other.turn
                    && Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(parentToolCallId, other.parentToolCallId)
                    && Objects.equals(toolCall, other.toolCall)
                    && Objects.equals(tool, other.tool)
                    && Objects.equals(arguments, other.arguments)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(context, other.context);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, turn, parentToolCallId, toolCall, tool, arguments, cancellation, context);
        }

        @Override
        public String toString() {
            return "ToolCall[sessionId=" + sessionId + ", turn=" + turn + ", parentToolCallId=" + parentToolCallId
                    + ", toolCall=" + toolCall + ", tool=" + tool + ", arguments=" + arguments + ", cancellation="
                    + cancellation + ", context=" + context + "]";
        }
    }

    private static List<Message> append(List<Message> base, Message... extra) {
        List<Message> merged = new ArrayList<>(base.size() + extra.length);
        merged.addAll(base);
        Collections.addAll(merged, extra);
        return merged;
    }
}
