package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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

    /** Composes this interceptor before {@code after} across all four lifecycle stages. */
    default AgentInterceptor andThen(AgentInterceptor after) {
        Objects.requireNonNull(after, "after");
        List<AgentInterceptor> members = new ArrayList<>(4);
        flattenInto(List.of(this, after), members);
        return new CompositeInterceptor(List.copyOf(members));
    }

    static List<AgentInterceptor> flatten(List<AgentInterceptor> first, List<AgentInterceptor> second) {
        List<AgentInterceptor> all = new ArrayList<>(first.size() + second.size());
        flattenInto(first, all);
        flattenInto(second, all);
        return List.copyOf(all);
    }

    private static void flattenInto(List<AgentInterceptor> source, List<AgentInterceptor> target) {
        for (AgentInterceptor i : source) {
            if (i instanceof CompositeInterceptor c) target.addAll(c.members);
            else target.add(i);
        }
    }

    static AgentInterceptor aroundRun(BiFunction<RunCall, Chain<RunCall, AgentResponse>, AgentResponse> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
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
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                return fn.apply(call, next);
            }
        };
    }

    static AgentInterceptor aroundTool(BiFunction<ToolCall, Chain<ToolCall, ToolResult>, ToolResult> fn) {
        Objects.requireNonNull(fn, "fn");
        return new AgentInterceptor() {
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
        private final CallMeta meta;
        private final Agent agent;
        private final List<Message> inputMessages;
        private final String systemPrompt;
        private final List<Message> injectedMessages;

        RunCall(
                CallMeta meta,
                Agent agent,
                List<Message> inputMessages,
                String systemPrompt,
                List<Message> injectedMessages) {
            this.meta = meta;
            this.agent = Objects.requireNonNull(agent, "agent");
            this.inputMessages = inputMessages == null ? List.of() : List.copyOf(inputMessages);
            this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
            this.injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
        }

        public String sessionId() {
            return meta.sessionId();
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
            return meta.cancellation();
        }

        public RunContext context() {
            return meta.context();
        }

        public void reportError(Throwable error) {
            meta.reportError(error);
        }

        public RunCall withInputMessages(List<Message> updated) {
            return new RunCall(meta, agent, updated, systemPrompt, injectedMessages);
        }

        public RunCall withSystemPrompt(String updated) {
            return new RunCall(meta, agent, inputMessages, updated, injectedMessages);
        }

        public RunCall appendSystemPrompt(String section) {
            if (section == null || section.isBlank()) return this;
            return withSystemPrompt(systemPrompt.isBlank() ? section : systemPrompt + "\n\n" + section);
        }

        public RunCall injectContext(Message... extra) {
            return extra == null || extra.length == 0
                    ? this
                    : new RunCall(meta, agent, inputMessages, systemPrompt, append(injectedMessages, extra));
        }

        @Override
        public String toString() {
            return "RunCall[sessionId=" + meta.sessionId() + ", model="
                    + agent.model().info().id() + ", inputMessages=" + inputMessages.size() + "]";
        }
    }

    final class TurnCall {
        private final CallMeta meta;
        private final SessionState state;
        private final List<Message> pendingMessages;
        private final Optional<TurnOutcome> previousTurn;

        TurnCall(CallMeta meta, SessionState state, List<Message> pendingMessages, Optional<TurnOutcome> previousTurn) {
            this.meta = meta;
            this.state = Objects.requireNonNull(state, "state");
            this.pendingMessages = pendingMessages == null ? List.of() : List.copyOf(pendingMessages);
            this.previousTurn = previousTurn == null ? Optional.empty() : previousTurn;
        }

        public String sessionId() {
            return meta.sessionId();
        }

        public int turn() {
            return meta.turn();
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
            return meta.cancellation();
        }

        public RunContext context() {
            return meta.context();
        }

        public TurnCall withState(SessionState updated) {
            return new TurnCall(meta, Objects.requireNonNull(updated, "updated"), pendingMessages, previousTurn);
        }

        public TurnCall withState(UnaryOperator<SessionState> transform) {
            return withState(Objects.requireNonNull(transform, "transform").apply(state));
        }

        public TurnCall withPendingMessages(List<Message> updated) {
            return new TurnCall(meta, state, updated, previousTurn);
        }

        public TurnCall injectMessages(Message... extra) {
            return extra == null || extra.length == 0 ? this : withPendingMessages(append(pendingMessages, extra));
        }

        @Override
        public String toString() {
            return "TurnCall[sessionId=" + meta.sessionId() + ", turn=" + meta.turn() + "]";
        }
    }

    final class TurnOutcome {

        public enum Action {
            DEFAULT,
            CONTINUE,
            END
        }

        private final Message.Assistant assistant;
        private final List<Message.ToolResult> toolResults;
        private final List<Message> history;
        private final Usage cumulativeUsage;
        private final Action action;
        private final List<Message> followUpMessages;

        TurnOutcome(
                Message.Assistant assistant,
                List<Message.ToolResult> toolResults,
                List<Message> history,
                Usage cumulativeUsage,
                Action action,
                List<Message> followUpMessages) {
            this.assistant = assistant;
            this.toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
            this.history = history == null ? List.of() : List.copyOf(history);
            this.cumulativeUsage = cumulativeUsage == null ? Usage.ZERO : cumulativeUsage;
            this.action = action == null ? Action.DEFAULT : action;
            this.followUpMessages = followUpMessages == null ? List.of() : List.copyOf(followUpMessages);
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

        public Action action() {
            return action;
        }

        public List<Message> followUpMessages() {
            return followUpMessages;
        }

        public TurnOutcome withAction(Action nextAction, List<Message> nextFollowUps) {
            return new TurnOutcome(assistant, toolResults, history, cumulativeUsage, nextAction, nextFollowUps);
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
        public String toString() {
            return "TurnOutcome[action=" + action + ", toolResults=" + toolResults.size() + "]";
        }
    }

    final class ModelCall {
        record CompactionBinding(
                Supplier<List<Message>> persistedHistory,
                BiFunction<Compaction.Request, Supplier<Compaction>, Optional<List<Message>>> dispatch) {}

        private final CallMeta meta;
        private final ChatModel model;
        private final ChatModel.Request request;
        private final List<AgentTool<?>> tools;
        private final CompactionBinding compactionBinding;

        ModelCall(
                CallMeta meta,
                ChatModel model,
                ChatModel.Request request,
                List<AgentTool<?>> tools,
                CompactionBinding compactionBinding) {
            this.meta = meta;
            this.model = Objects.requireNonNull(model, "model");
            this.request = Objects.requireNonNull(request, "request");
            this.tools = tools == null ? List.of() : List.copyOf(tools);
            this.compactionBinding = compactionBinding;
        }

        public String sessionId() {
            return meta.sessionId();
        }

        public int turn() {
            return meta.turn();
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
            return meta.cancellation();
        }

        public RunContext context() {
            return meta.context();
        }

        public ModelCall withModel(ChatModel other) {
            Objects.requireNonNull(other, "other");
            return new ModelCall(
                    meta,
                    other,
                    new ChatModel.Request(other.info(), request.prompt(), request.options(), meta.sessionId()),
                    tools,
                    compactionBinding);
        }

        public ModelCall withRequest(ChatModel.Request updated) {
            return new ModelCall(meta, model, Objects.requireNonNull(updated, "updated"), tools, compactionBinding);
        }

        /** Replaces tools active for this turn (both declared to the model and executable). */
        public ModelCall withTools(Collection<? extends AgentTool<?>> updatedTools) {
            Objects.requireNonNull(updatedTools, "updatedTools");
            Map<String, AgentTool<?>> merged = new LinkedHashMap<>();
            for (AgentTool<?> t : updatedTools)
                merged.put(Objects.requireNonNull(t, "tool").name(), t);
            List<AgentTool<?>> nextTools = List.copyOf(merged.values());
            return new ModelCall(
                    meta,
                    model,
                    request.withPrompt(request.prompt().withTools(AgentTool.declarations(nextTools))),
                    nextTools,
                    compactionBinding);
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
            return compact(Compaction.Request.manual(meta.cancellation()), ignored -> compaction);
        }

        public ModelCall compact(Compaction.Request compactionRequest, Function<List<Message>, Compaction> summarizer) {
            Objects.requireNonNull(compactionRequest, "compactionRequest");
            Objects.requireNonNull(summarizer, "summarizer");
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
        public String toString() {
            return "ModelCall[sessionId=" + meta.sessionId() + ", turn=" + meta.turn() + ", model="
                    + model.info().id() + ", tools=" + tools.size() + "]";
        }
    }

    final class ToolCall {
        private final CallMeta meta;
        private final String parentToolCallId;
        private final Content.ToolCall toolCall;
        private final AgentTool<?> tool;
        private final Map<String, Object> arguments;
        private final Approval.Decision resumedDecision;

        /** Convenience factory for interceptor unit tests and synthetic tool calls. */
        public static ToolCall of(String sessionId, int turn, Content.ToolCall toolCall) {
            return new ToolCall(
                    new CallMeta(sessionId, turn, CancellationToken.none(), new RunContext(), Agent.NOOP_ERROR_HANDLER),
                    null,
                    toolCall,
                    null,
                    Map.of(),
                    null);
        }

        ToolCall(
                CallMeta meta,
                String parentToolCallId,
                Content.ToolCall toolCall,
                AgentTool<?> tool,
                Map<String, Object> arguments,
                Approval.Decision resumedDecision) {
            this.meta = meta;
            this.parentToolCallId = parentToolCallId;
            this.toolCall = Objects.requireNonNull(toolCall, "toolCall");
            this.tool = tool;
            this.arguments = JsonCodec.immutableMap(arguments);
            this.resumedDecision = resumedDecision;
        }

        public String sessionId() {
            return meta.sessionId();
        }

        public int turn() {
            return meta.turn();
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
            return meta.cancellation();
        }

        public RunContext context() {
            return meta.context();
        }

        /** Pre-resolved approval decision supplied via {@link AgentSession#resume(AgentSession.ResumeInput)}. */
        public Optional<Approval.Decision> resumedDecision() {
            return Optional.ofNullable(resumedDecision);
        }

        /** Reports a non-fatal diagnostic error to the active agent's error handler. */
        public void reportError(Throwable error) {
            meta.reportError(error);
        }

        public ToolCall withArguments(Map<String, Object> updated) {
            return new ToolCall(meta, parentToolCallId, toolCall, tool, updated, resumedDecision);
        }

        @Override
        public String toString() {
            return "ToolCall[sessionId=" + meta.sessionId() + ", turn=" + meta.turn() + ", tool=" + toolCall.name()
                    + ", toolCallId=" + toolCall.id() + ", parentToolCallId=" + parentToolCallId + "]";
        }
    }

    private static List<Message> append(List<Message> base, Message... extra) {
        List<Message> merged = new ArrayList<>(base.size() + extra.length);
        merged.addAll(base);
        Collections.addAll(merged, extra);
        return merged;
    }
}

final class CompositeInterceptor implements AgentInterceptor {
    final List<AgentInterceptor> members;

    CompositeInterceptor(List<AgentInterceptor> members) {
        this.members = members;
    }

    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        return Chain.execute(members, AgentInterceptor::interceptRun, call, next::proceed);
    }

    @Override
    public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
        return Chain.execute(members, AgentInterceptor::interceptTurn, call, next::proceed);
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        return Chain.execute(members, AgentInterceptor::interceptModel, call, next::proceed);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        return Chain.execute(members, AgentInterceptor::interceptTool, call, next::proceed);
    }
}
