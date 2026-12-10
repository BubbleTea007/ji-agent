package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Peer-to-peer multi-agent control transfer (Handoff), complementing subagent delegation
 * ({@link Agent#asTool}).
 *
 * <p>Declare handoff destinations as ordinary {@link AgentTool}s via {@link #to} (so they work
 * natively with {@link Approval}, {@link AgentInterceptor}, and streaming events), then run a
 * stateless or multi-turn sticky session via {@link #from(Agent)}.
 */
public final class Handoff {
    public static final int DEFAULT_MAX_HANDOFFS = 10;

    private Handoff() {}

    /** Input schema exposed to the model on a handoff tool. */
    public record Input(
            @Description("Optional brief reason or context summary for transferring control.")
            Optional<String> reason) {
        public Input {
            reason = reason == null ? Optional.empty() : reason;
        }
    }

    /** Immutable handoff payload carried in {@link ToolResult#details()} when a handoff tool executes. */
    public record Transfer(Agent target, String toolName, String reason, UnaryOperator<List<Message>> inputFilter) {
        public Transfer {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(toolName, "toolName");
            reason = reason == null ? "" : reason;
        }
    }

    /** Event delivered to {@code onHandoff} observers whenever control transfers to another {@link Agent}. */
    public record Event(Agent from, Agent to, String toolName, String reason, int handoffCount) {}

    /** Creates a handoff tool transferring control to {@code target}. */
    public static AgentTool<Input> to(String toolName, String description, Agent target) {
        return builder(toolName, description, target).build();
    }

    /**
     * Creates a lazily resolved handoff tool, enabling cyclic handoff graphs (e.g. {@code A <-> B})
     * between immutable {@link Agent} instances.
     */
    public static AgentTool<Input> to(String toolName, String description, Supplier<Agent> targetSupplier) {
        return builder(toolName, description, targetSupplier).build();
    }

    public static ToolBuilder builder(String toolName, String description, Agent target) {
        Objects.requireNonNull(target, "target");
        return new ToolBuilder(toolName, description, () -> target);
    }

    public static ToolBuilder builder(String toolName, String description, Supplier<Agent> targetSupplier) {
        return new ToolBuilder(toolName, description, targetSupplier);
    }

    /** Creates an immutable multi-agent {@link Runner} starting at {@code initialAgent}. */
    public static Runner from(Agent initialAgent) {
        return new Runner(Objects.requireNonNull(initialAgent, "initialAgent"), DEFAULT_MAX_HANDOFFS, List.of());
    }

    public static final class ToolBuilder {
        private final String toolName;
        private final String description;
        private final Supplier<Agent> targetSupplier;
        private UnaryOperator<List<Message>> inputFilter;
        private BiConsumer<Transfer, AgentTool.Context> onHandoff;

        private ToolBuilder(String toolName, String description, Supplier<Agent> targetSupplier) {
            this.toolName = Objects.requireNonNull(toolName, "toolName");
            this.description = description == null ? "" : description;
            this.targetSupplier = Objects.requireNonNull(targetSupplier, "targetSupplier");
        }

        /** Optional non-destructive filter transforming history visible to the receiving agent. */
        public ToolBuilder inputFilter(UnaryOperator<List<Message>> filter) {
            this.inputFilter = filter;
            return this;
        }

        /** Optional side-effect callback executed when the handoff tool is invoked. */
        public ToolBuilder onHandoff(BiConsumer<Transfer, AgentTool.Context> listener) {
            this.onHandoff = listener;
            return this;
        }

        public AgentTool<Input> build() {
            UnaryOperator<List<Message>> filter = this.inputFilter;
            BiConsumer<Transfer, AgentTool.Context> listener = this.onHandoff;
            return AgentTool.of(toolName, description, Input.class, (input, ctx) -> {
                        Agent target = Objects.requireNonNull(
                                targetSupplier.get(), "Handoff target supplier returned null for tool: " + toolName);
                        String reason =
                                input != null ? input.reason().orElse("").trim() : "";
                        Transfer transfer = new Transfer(target, toolName, reason, filter);
                        if (listener != null) listener.accept(transfer, ctx);
                        String ack = reason.isEmpty()
                                ? "Transferred control via " + toolName + "."
                                : "Transferred control via " + toolName + ": " + reason;
                        return ToolResult.terminating(ack, transfer);
                    })
                    .sequential();
        }
    }

    /** Immutable, thread-safe {@link AgentRunner} routing single-shot or multi-turn handoff sessions. */
    public static final class Runner implements AgentRunner {
        private final Agent initialAgent;
        private final int maxHandoffs;
        private final List<Consumer<Event>> listeners;

        private Runner(Agent initialAgent, int maxHandoffs, List<Consumer<Event>> listeners) {
            if (maxHandoffs < 0) throw new IllegalArgumentException("maxHandoffs must be >= 0");
            this.initialAgent = initialAgent;
            this.maxHandoffs = maxHandoffs;
            this.listeners = List.copyOf(listeners);
        }

        public Agent initialAgent() {
            return initialAgent;
        }

        public int maxHandoffs() {
            return maxHandoffs;
        }

        public Runner maxHandoffs(int value) {
            return new Runner(initialAgent, value, listeners);
        }

        public Runner onHandoff(Consumer<Event> listener) {
            List<Consumer<Event>> next = new ArrayList<>(listeners.size() + 1);
            next.addAll(listeners);
            next.add(Objects.requireNonNull(listener, "listener"));
            return new Runner(initialAgent, maxHandoffs, next);
        }

        public Session newSession() {
            return newSession(UUID.randomUUID().toString(), AgentSession.History.inMemory(List.of()));
        }

        public Session newSession(String sessionId) {
            return newSession(sessionId, AgentSession.History.inMemory(List.of()));
        }

        public Session newSession(String sessionId, AgentSession.History history) {
            return new Session(this, sessionId, history);
        }

        @Override
        public AgentStream stream(List<Message> input) {
            List<Message> snap = List.copyOf(Objects.requireNonNull(input, "input"));
            return new AgentStream(
                    () -> initialAgent.tools().stream()
                            .anyMatch(t -> t.metadata().exposure().isModelVisible()),
                    config -> {
                        try (Session transientSession = newSession()) {
                            return transientSession.execute(config, snap);
                        }
                    });
        }
    }

    /**
     * Stateful multi-turn handoff session sharing one {@link AgentSession.History} while preserving
     * the currently active specialist {@link Agent} across subsequent turns.
     */
    public static final class Session implements AgentRunner, AutoCloseable {
        private final Runner runner;
        private final String id;
        private final AgentSession.History history;
        private final AtomicReference<Agent> currentAgent;
        private final AtomicReference<AgentSession.History> activeView;
        private final AtomicReference<AgentSession> activeLeg = new AtomicReference<>();
        private final AtomicBoolean running = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();

        private Session(Runner runner, String id, AgentSession.History history) {
            this.runner = Objects.requireNonNull(runner, "runner");
            this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
            this.history = Objects.requireNonNull(history, "history");
            this.currentAgent = new AtomicReference<>(runner.initialAgent);
            this.activeView = new AtomicReference<>(history);
        }

        public String id() {
            return id;
        }

        public Agent currentAgent() {
            return currentAgent.get();
        }

        public List<Message> messages() {
            return history.snapshot();
        }

        public boolean isRunning() {
            return running.get();
        }

        public void abort() {
            AgentSession leg = activeLeg.get();
            if (leg != null) leg.abort();
        }

        /** Resets backing history and restores control back to the initial entry agent. */
        public boolean reset() {
            ensureOpen();
            if (running.get()) throw new IllegalStateException("Handoff session is running");
            if (!history.reset()) return false;
            currentAgent.set(runner.initialAgent);
            activeView.set(history);
            return true;
        }

        @Override
        public AgentStream stream(List<Message> input) {
            List<Message> snap = List.copyOf(Objects.requireNonNull(input, "input"));
            return new AgentStream(
                    () -> currentAgent.get().tools().stream()
                            .anyMatch(t -> t.metadata().exposure().isModelVisible()),
                    config -> execute(config, snap));
        }

        private AgentResponse execute(Run.Config config, List<Message> initialInput) {
            ensureOpen();
            if (!running.compareAndSet(false, true)) {
                throw new IllegalStateException("Handoff session is already running");
            }
            Instant started = Instant.now();
            AgentEvent.Listener outerEvents = config.events();
            outerEvents.accept(new AgentEvent.AgentStart(id));
            try (CancellationToken runCancel = CancellationToken.linked(config.cancellation())) {
                List<Message> legInput = initialInput;
                List<Message> aggregatedNew = new ArrayList<>();
                Usage totalUsage = Usage.ZERO;
                AgentResponse.Metrics totalMetrics = AgentResponse.Metrics.EMPTY;
                int totalTurns = 0;
                int handoffs = 0;
                Message.Assistant finalMessage = null;

                while (true) {
                    runCancel.throwIfCancelled();
                    Agent agent = currentAgent.get();
                    AgentSession.History legHistory = activeView.get();
                    AtomicReference<Transfer> capturedTransfer = new AtomicReference<>();

                    AgentInterceptor captureInterceptor = AgentInterceptor.afterTool((call, result) -> {
                        if (result != null && result.terminating() && result.details() instanceof Transfer t) {
                            capturedTransfer.compareAndSet(null, t);
                        }
                        return result;
                    });
                    List<AgentInterceptor> legInterceptors =
                            new ArrayList<>(config.extraInterceptors().size() + 1);
                    legInterceptors.addAll(config.extraInterceptors());
                    legInterceptors.add(captureInterceptor);

                    AgentEvent.Listener forwardEvents = AgentEvent.Listener.safe(ev -> {
                        if (ev instanceof AgentEvent.AgentStart
                                || ev instanceof AgentEvent.AgentEnd
                                || ev instanceof AgentEvent.AgentFailed) {
                            return;
                        }
                        outerEvents.accept(ev);
                    });

                    Run.Config legConfig = new Run.Config(
                            config.options(),
                            config.extraTools(),
                            legInterceptors,
                            forwardEvents,
                            runCancel,
                            config.parentToolCallId());

                    AgentSession leg = agent.newSession(id, new NonClosingHistory(legHistory));
                    activeLeg.set(leg);
                    AgentResponse legResponse;
                    try {
                        legResponse = leg.runWithConfig(legConfig, legInput, false);
                    } finally {
                        activeLeg.compareAndSet(leg, null);
                        leg.close();
                    }

                    finalMessage = legResponse.finalMessage();
                    aggregatedNew.addAll(legResponse.newMessages());
                    totalUsage = totalUsage.plus(legResponse.usage());
                    totalMetrics = totalMetrics.plus(legResponse.metrics());
                    totalTurns += legResponse.turns();

                    Transfer transfer = capturedTransfer.get();
                    if (transfer == null) break;

                    handoffs++;
                    if (handoffs > runner.maxHandoffs) {
                        throw new JiException(
                                JiException.Code.BUDGET_EXCEEDED,
                                "Exceeded maxHandoffs (" + runner.maxHandoffs + ") at tool " + transfer.toolName());
                    }

                    currentAgent.set(transfer.target());
                    activeView.set(
                            transfer.inputFilter() != null
                                    ? new FilteredHistory(history, transfer.inputFilter())
                                    : history);
                    notifyHandoff(
                            new Event(agent, transfer.target(), transfer.toolName(), transfer.reason(), handoffs));
                    legInput = List.of();
                }

                AgentResponse response = new AgentResponse(
                        finalMessage,
                        aggregatedNew,
                        history.snapshot(),
                        totalUsage,
                        totalTurns,
                        Duration.between(started, Instant.now()),
                        totalMetrics);
                outerEvents.accept(new AgentEvent.AgentEnd(response));
                return response;
            } catch (RuntimeException | Error error) {
                outerEvents.accept(new AgentEvent.AgentFailed(error));
                throw error;
            } finally {
                running.set(false);
            }
        }

        private void notifyHandoff(Event event) {
            for (Consumer<Event> listener : runner.listeners) {
                try {
                    listener.accept(event);
                } catch (RuntimeException ignored) {
                }
            }
        }

        private void ensureOpen() {
            if (closed.get()) throw new IllegalStateException("Handoff session is closed");
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            abort();
            history.onClose();
        }
    }

    /** Wraps a shared {@link AgentSession.History} so per-leg session close does not close the outer history. */
    private static class NonClosingHistory implements AgentSession.History {
        final AgentSession.History delegate;

        NonClosingHistory(AgentSession.History delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<Message> snapshot() {
            return delegate.snapshot();
        }

        @Override
        public void append(Message message) {
            delegate.append(message);
        }

        @Override
        public Optional<List<Message>> compact(Compaction compaction) {
            return delegate.compact(compaction);
        }

        @Override
        public Optional<List<Message>> compact(Compaction.Request request, Supplier<Compaction> summarizer) {
            return delegate.compact(request, summarizer);
        }

        @Override
        public void persistState(SessionState state) {
            delegate.persistState(state);
        }

        @Override
        public void appendUsage(String source, String provider, String modelId, Usage usage) {
            delegate.appendUsage(source, provider, modelId, usage);
        }

        @Override
        public boolean reset() {
            return delegate.reset();
        }

        @Override
        public void onClose() {
            // Owned by Handoff.Session.close().
        }
    }

    private static final class FilteredHistory extends NonClosingHistory {
        private final UnaryOperator<List<Message>> filter;

        FilteredHistory(AgentSession.History delegate, UnaryOperator<List<Message>> filter) {
            super(delegate);
            this.filter = filter;
        }

        @Override
        public List<Message> snapshot() {
            List<Message> base = delegate.snapshot();
            List<Message> filtered = filter.apply(base);
            return filtered == null ? base : List.copyOf(filtered);
        }
    }
}
