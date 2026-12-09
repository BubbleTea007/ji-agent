package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.github.bubbletea007.ji.ai.CancellationToken;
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
 * each carrying two pure Java 21 {@code record}s ({@code Call} → {@code Result}).
 */
public interface AgentInterceptor {

    @FunctionalInterface
    interface Chain<C, R> {
        R proceed(C call);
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

    /** Composes this interceptor before {@code after} across all four lifecycle stages. */
    default AgentInterceptor andThen(AgentInterceptor after) {
        Objects.requireNonNull(after, "after");
        AgentInterceptor first = this;
        return new FunctionalInterceptor(
                (c, next) -> first.interceptRun(c, x -> after.interceptRun(x, next)),
                (c, next) -> first.interceptTurn(c, x -> after.interceptTurn(x, next)),
                (c, next) -> first.interceptModel(c, x -> after.interceptModel(x, next)),
                (c, next) -> first.interceptTool(c, x -> after.interceptTool(x, next)));
    }

    static AgentInterceptor aroundRun(BiFunction<RunCall, Chain<RunCall, AgentResponse>, AgentResponse> fn) {
        return new FunctionalInterceptor(Objects.requireNonNull(fn, "fn"), null, null, null);
    }

    static AgentInterceptor aroundTurn(BiFunction<TurnCall, Chain<TurnCall, TurnOutcome>, TurnOutcome> fn) {
        return new FunctionalInterceptor(null, Objects.requireNonNull(fn, "fn"), null, null);
    }

    static AgentInterceptor aroundModel(
            BiFunction<ModelCall, Chain<ModelCall, Message.Assistant>, Message.Assistant> fn) {
        return new FunctionalInterceptor(null, null, Objects.requireNonNull(fn, "fn"), null);
    }

    static AgentInterceptor aroundTool(BiFunction<ToolCall, Chain<ToolCall, ToolResult>, ToolResult> fn) {
        return new FunctionalInterceptor(null, null, null, Objects.requireNonNull(fn, "fn"));
    }

    static AgentInterceptor beforeRun(UnaryOperator<RunCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundRun((call, next) -> {
            RunCall u = transform.apply(call);
            return next.proceed(u != null ? u : call);
        });
    }

    static AgentInterceptor afterRun(BiFunction<RunCall, AgentResponse, AgentResponse> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundRun((call, next) -> {
            AgentResponse r = next.proceed(call);
            AgentResponse u = handler.apply(call, r);
            return u != null ? u : r;
        });
    }

    static AgentInterceptor beforeTurn(UnaryOperator<TurnCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundTurn((call, next) -> {
            TurnCall u = transform.apply(call);
            return next.proceed(u != null ? u : call);
        });
    }

    static AgentInterceptor afterTurn(UnaryOperator<TurnOutcome> handler) {
        Objects.requireNonNull(handler, "handler");
        return afterTurn((call, outcome) -> handler.apply(outcome));
    }

    static AgentInterceptor afterTurn(BiFunction<TurnCall, TurnOutcome, TurnOutcome> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundTurn((call, next) -> {
            TurnOutcome o = next.proceed(call);
            TurnOutcome u = handler.apply(call, o);
            return u != null ? u : o;
        });
    }

    static AgentInterceptor beforeModel(UnaryOperator<ModelCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundModel((call, next) -> {
            ModelCall u = transform.apply(call);
            return next.proceed(u != null ? u : call);
        });
    }

    static AgentInterceptor afterModel(BiFunction<ModelCall, Message.Assistant, Message.Assistant> handler) {
        Objects.requireNonNull(handler, "handler");
        return aroundModel((call, next) -> {
            Message.Assistant r = next.proceed(call);
            Message.Assistant u = handler.apply(call, r);
            return u != null ? u : r;
        });
    }

    /** Transforms {@link ToolCall} (e.g. rewriting arguments) before downstream execution. */
    static AgentInterceptor beforeTool(UnaryOperator<ToolCall> transform) {
        Objects.requireNonNull(transform, "transform");
        return aroundTool((call, next) -> {
            ToolCall u = transform.apply(call);
            return next.proceed(u != null ? u : call);
        });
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
            ToolResult u = transform.apply(call, r);
            return u != null ? u : r;
        });
    }

    /**
     * Truncates oversized text tool outputs to {@code maxChars} using head+tail preservation so
     * custom {@code @Tool} or external MCP results cannot blow up the context window.
     */
    static AgentInterceptor truncateToolOutput(int maxChars) {
        if (maxChars <= 0) throw new IllegalArgumentException("maxChars must be > 0");
        return afterTool((call, result) -> {
            if (result == null || result.content().isEmpty()) return result;
            int totalChars = 0;
            for (Content block : result.content()) {
                if (block instanceof Content.Text t) totalChars += t.text().length();
            }
            if (totalChars <= maxChars) return result;
            List<Content> trimmed = new ArrayList<>(result.content().size());
            int remaining = maxChars;
            for (Content block : result.content()) {
                if (block instanceof Content.Text t) {
                    String text = t.text();
                    if (remaining <= 0) continue;
                    if (text.length() <= remaining) {
                        trimmed.add(t);
                        remaining -= text.length();
                    } else {
                        trimmed.add(Content.text(truncateMiddle(text, remaining)));
                        remaining = 0;
                    }
                } else {
                    trimmed.add(block);
                }
            }
            return new ToolResult(trimmed, result.isError(), result.terminating(), result.usage(), result.details());
        });
    }

    /**
     * Guards against tool-call doom loops by short-circuiting any tool invoked more than
     * {@code maxRepeats} times with identical arguments within the same run. Safe for concurrent
     * runs on a singleton {@link Agent} and parallel tool batches.
     */
    static AgentInterceptor loopGuard(int maxRepeats) {
        if (maxRepeats < 1) throw new IllegalArgumentException("maxRepeats must be >= 1");
        InheritableThreadLocal<ConcurrentHashMap<String, AtomicInteger>> perRun = new InheritableThreadLocal<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                ConcurrentHashMap<String, AtomicInteger> previous = perRun.get();
                perRun.set(new ConcurrentHashMap<>());
                try {
                    return next.proceed(call);
                } finally {
                    if (previous != null) perRun.set(previous);
                    else perRun.remove();
                }
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                ConcurrentHashMap<String, AtomicInteger> counts = perRun.get();
                if (counts != null) {
                    String key = call.toolCall().name() + ":" + JsonCodec.write(call.arguments());
                    int seen = counts.computeIfAbsent(key, ignored -> new AtomicInteger())
                            .incrementAndGet();
                    if (seen > maxRepeats) {
                        return ToolResult.error("Loop guard triggered: tool \""
                                + call.toolCall().name()
                                + "\" was invoked "
                                + seen
                                + " times with identical arguments in this run. Try a different approach or conclude.");
                    }
                }
                return next.proceed(call);
            }
        };
    }

    private static String truncateMiddle(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        int removed = text.length() - maxChars;
        String marker = "\n... [truncated " + removed + " chars] ...\n";
        if (maxChars <= marker.length() + 8) return text.substring(0, maxChars);
        int keep = maxChars - marker.length();
        int head = (int) Math.ceil(keep * 0.6);
        int tail = keep - head;
        return text.substring(0, head) + marker + text.substring(text.length() - tail);
    }

    record RunCall(
            String sessionId,
            Agent agent,
            List<Message> inputMessages,
            String systemPrompt,
            List<Message> injectedMessages,
            CancellationToken cancellation) {
        public RunCall {
            Objects.requireNonNull(agent, "agent");
            inputMessages = inputMessages == null ? List.of() : List.copyOf(inputMessages);
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public RunCall withInputMessages(List<Message> updated) {
            return new RunCall(sessionId, agent, updated, systemPrompt, injectedMessages, cancellation);
        }

        public RunCall withSystemPrompt(String updated) {
            return new RunCall(sessionId, agent, inputMessages, updated, injectedMessages, cancellation);
        }

        public RunCall appendSystemPrompt(String section) {
            if (section == null || section.isBlank()) return this;
            String merged = systemPrompt.isBlank() ? section : systemPrompt + "\n\n" + section;
            return withSystemPrompt(merged);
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
                            cancellation);
        }
    }

    /** Immutable per-turn context entering {@link #interceptTurn} prior to {@link AgentEvent.TurnStart}. */
    record TurnCall(
            String sessionId,
            int turn,
            SessionState state,
            List<Message> pendingMessages,
            Optional<TurnOutcome> previousTurn,
            CancellationToken cancellation) {
        public TurnCall {
            Objects.requireNonNull(state, "state");
            pendingMessages = pendingMessages == null ? List.of() : List.copyOf(pendingMessages);
            previousTurn = previousTurn == null ? Optional.empty() : previousTurn;
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public TurnCall withState(SessionState updated) {
            return new TurnCall(
                    sessionId,
                    turn,
                    Objects.requireNonNull(updated, "updated"),
                    pendingMessages,
                    previousTurn,
                    cancellation);
        }

        public TurnCall withState(UnaryOperator<SessionState> transform) {
            return withState(Objects.requireNonNull(transform, "transform").apply(state));
        }

        public TurnCall withPendingMessages(List<Message> updated) {
            return new TurnCall(sessionId, turn, state, updated, previousTurn, cancellation);
        }

        public TurnCall injectMessages(Message... extra) {
            return extra == null || extra.length == 0 ? this : withPendingMessages(append(pendingMessages, extra));
        }
    }

    /** Completed turn snapshot + loop continuation control returned from {@link #interceptTurn}. */
    record TurnOutcome(
            String sessionId,
            int turn,
            Message.Assistant assistant,
            List<Message.ToolResult> toolResults,
            List<Message> history,
            Usage cumulativeUsage,
            CancellationToken cancellation,
            Action action,
            List<Message> followUpMessages) {

        public enum Action {
            DEFAULT,
            CONTINUE,
            END
        }

        public TurnOutcome {
            toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
            history = history == null ? List.of() : List.copyOf(history);
            cumulativeUsage = cumulativeUsage == null ? Usage.ZERO : cumulativeUsage;
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            action = action == null ? Action.DEFAULT : action;
            followUpMessages = followUpMessages == null ? List.of() : List.copyOf(followUpMessages);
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
    }

    /** Immutable model call record; {@link #compact} binds to the active {@code Run} on the interceptor thread. */
    record ModelCall(
            String sessionId,
            int turn,
            ChatModel model,
            ChatModel.Request request,
            List<AgentTool<?>> tools,
            CancellationToken cancellation) {

        static final ThreadLocal<CompactionBinding> ACTIVE_COMPACTOR = new ThreadLocal<>();

        record CompactionBinding(
                Supplier<List<Message>> persistedHistory,
                BiFunction<Compaction.Request, Supplier<Compaction>, Optional<List<Message>>> dispatch) {}

        public ModelCall {
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(request, "request");
            tools = tools == null ? List.of() : List.copyOf(tools);
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public ModelCall withModel(ChatModel other) {
            Objects.requireNonNull(other, "other");
            return new ModelCall(
                    sessionId,
                    turn,
                    other,
                    new ChatModel.Request(other.info(), request.context(), request.options(), sessionId),
                    tools,
                    cancellation);
        }

        public ModelCall withRequest(ChatModel.Request updated) {
            return new ModelCall(
                    sessionId, turn, model, Objects.requireNonNull(updated, "updated"), tools, cancellation);
        }

        /** Replaces or appends tools active for this turn (both declared to the model and executable). */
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
                    request.withContext(request.context().withTools(AgentTool.declarations(nextTools))),
                    nextTools,
                    cancellation);
        }

        public ModelCall withTool(AgentTool<?> tool) {
            Objects.requireNonNull(tool, "tool");
            List<AgentTool<?>> combined = new ArrayList<>(tools.size() + 1);
            combined.addAll(tools);
            combined.add(tool);
            return withTools(combined);
        }

        /** Applies an already-computed {@link Compaction} to the active session history and request context. */
        public ModelCall compact(Compaction compaction) {
            Objects.requireNonNull(compaction, "compaction");
            return compact(Compaction.Request.manual(cancellation), ignored -> compaction);
        }

        /**
         * Triggers compaction with a lazy {@code summarizer} evaluated only if no {@code SessionHook}
         * vetoes or overrides it, computing indices against the true persisted history.
         */
        public ModelCall compact(Compaction.Request compactionRequest, Function<List<Message>, Compaction> summarizer) {
            Objects.requireNonNull(compactionRequest, "compactionRequest");
            Objects.requireNonNull(summarizer, "summarizer");
            CompactionBinding binding = ACTIVE_COMPACTOR.get();
            if (binding == null) {
                List<Message> base = request.context().messages();
                Compaction c = summarizer.apply(base);
                if (c == null) return this;
                return withRequest(request.withContext(request.context().withMessages(c.applyTo(base))));
            }
            return binding.dispatch()
                    .apply(
                            compactionRequest,
                            () -> summarizer.apply(binding.persistedHistory().get()))
                    .map(msgs ->
                            withRequest(request.withContext(request.context().withMessages(msgs))))
                    .orElse(this);
        }
    }

    record ToolCall(
            String sessionId,
            int turn,
            String parentToolCallId,
            Content.ToolCall toolCall,
            AgentTool<?> tool,
            Map<String, Object> arguments,
            CancellationToken cancellation) {
        public ToolCall {
            Objects.requireNonNull(toolCall, "toolCall");
            arguments = JsonCodec.immutableMap(arguments);
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public ToolCall withArguments(Map<String, Object> updated) {
            return new ToolCall(sessionId, turn, parentToolCallId, toolCall, tool, updated, cancellation);
        }
    }

    private static List<Message> append(List<Message> base, Message... extra) {
        List<Message> merged = new ArrayList<>(base.size() + extra.length);
        merged.addAll(base);
        Collections.addAll(merged, extra);
        return merged;
    }
}

record FunctionalInterceptor(
        BiFunction<
                        AgentInterceptor.RunCall,
                        AgentInterceptor.Chain<AgentInterceptor.RunCall, AgentResponse>,
                        AgentResponse>
                runFn,
        BiFunction<
                        AgentInterceptor.TurnCall,
                        AgentInterceptor.Chain<AgentInterceptor.TurnCall, AgentInterceptor.TurnOutcome>,
                        AgentInterceptor.TurnOutcome>
                turnFn,
        BiFunction<
                        AgentInterceptor.ModelCall,
                        AgentInterceptor.Chain<AgentInterceptor.ModelCall, Message.Assistant>,
                        Message.Assistant>
                modelFn,
        BiFunction<AgentInterceptor.ToolCall, AgentInterceptor.Chain<AgentInterceptor.ToolCall, ToolResult>, ToolResult>
                toolFn)
        implements AgentInterceptor {

    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        return runFn != null ? runFn.apply(call, next) : next.proceed(call);
    }

    @Override
    public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
        return turnFn != null ? turnFn.apply(call, next) : next.proceed(call);
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        return modelFn != null ? modelFn.apply(call, next) : next.proceed(call);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        return toolFn != null ? toolFn.apply(call, next) : next.proceed(call);
    }
}
