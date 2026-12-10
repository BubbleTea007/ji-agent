package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Stateful multi-turn conversation session bound to an immutable {@link Agent}, backed by a unified
 * {@link History} persistence SPI and a single immutable {@link SessionState} source of truth.
 */
public final class AgentSession implements AgentRunner, AutoCloseable {
    public enum QueueMode {
        ONE_AT_A_TIME,
        ALL
    }

    /** Disposable handle unregistering an event or state listener on {@link #close()}. */
    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    /** Immutable snapshot of the session's live execution state. */
    public record RuntimeState(
            boolean running, Message.Assistant streamingMessage, Set<String> pendingToolCallIds, Throwable lastError) {
        public RuntimeState {
            pendingToolCallIds = pendingToolCallIds == null ? Set.of() : Set.copyOf(pendingToolCallIds);
        }
    }

    /** Read-only observer notified after {@link SessionState} has been atomically persisted and updated. */
    @FunctionalInterface
    public interface StateListener {
        void onStateChanged(SessionState previous, SessionState current);
    }

    /** Message-history and state persistence SPI owned exclusively by the underlying session store/log. */
    public interface History {
        List<Message> snapshot();

        void append(Message message);

        Optional<List<Message>> compact(Compaction compaction);

        /**
         * Lazy compaction entrypoint allowing {@code SessionInterceptor}s to veto or override before the
         * default summarizer runs.
         */
        default Optional<List<Message>> compact(Compaction.Request request, Supplier<Compaction> summarizer) {
            Compaction c = Objects.requireNonNull(summarizer, "summarizer").get();
            return c == null ? Optional.empty() : compact(c);
        }

        /** Persists {@code state} under the session's state lock before in-memory publication. */
        default void persistState(SessionState state) {}

        /** Records auxiliary model usage (e.g. subagent tool calls) outside main assistant messages. */
        default void appendUsage(String source, String provider, String modelId, Usage usage) {}

        /** Resets history; returns {@code false} if vetoed by a {@code SessionInterceptor}. */
        default boolean reset() {
            return true;
        }

        default void onClose() {}

        static History inMemory(List<Message> initial) {
            List<Message> store = new ArrayList<>();
            if (initial != null) store.addAll(initial);
            return new History() {
                @Override
                public synchronized List<Message> snapshot() {
                    return List.copyOf(store);
                }

                @Override
                public synchronized void append(Message message) {
                    store.add(message);
                }

                @Override
                public synchronized Optional<List<Message>> compact(Compaction compaction) {
                    List<Message> next =
                            Objects.requireNonNull(compaction, "compaction").applyTo(store);
                    store.clear();
                    store.addAll(next);
                    return Optional.of(next);
                }

                @Override
                public synchronized boolean reset() {
                    store.clear();
                    return true;
                }
            };
        }
    }

    private final Agent agent;
    private final String id;
    private final History history;
    private final MessageQueue steering = new MessageQueue();
    private final MessageQueue followUp = new MessageQueue();
    private final CopyOnWriteArrayList<AgentEvent.Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final SignalBus signalBus = new SignalBus();
    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicReference<SessionState> state;
    private final AtomicReference<Run> activeRun = new AtomicReference<>();
    private final AtomicReference<Throwable> lastError = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    AgentSession(Agent agent, String id, History history, SessionState initialState) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        this.history = Objects.requireNonNull(history, "history");
        this.state = new AtomicReference<>(initialState != null ? initialState : SessionState.fromAgent(agent));
    }

    public String id() {
        return id;
    }

    public Agent agent() {
        return agent;
    }

    public SessionState state() {
        return state.get();
    }

    public void setState(SessionState next) {
        Objects.requireNonNull(next, "next");
        updateState(ignored -> next);
    }

    /** Atomically computes, persists via {@link History#persistState}, and publishes a new {@link SessionState}. */
    public void updateState(UnaryOperator<SessionState> updater) {
        Objects.requireNonNull(updater, "updater");
        SessionState previous;
        SessionState next;
        stateLock.lock();
        try {
            ensureOpen();
            previous = state.get();
            next = Objects.requireNonNull(updater.apply(previous), "next");
            if (previous.equals(next)) return;
            history.persistState(next);
            state.set(next);
        } finally {
            stateLock.unlock();
        }
        for (StateListener listener : stateListeners) {
            try {
                listener.onStateChanged(previous, next);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Restores configuration state from persisted history without triggering persistence writes or state listeners. */
    public void restoreState(SessionState restored) {
        Objects.requireNonNull(restored, "restored");
        stateLock.lock();
        try {
            ensureOpen();
            state.set(restored);
        } finally {
            stateLock.unlock();
        }
    }

    public Subscription onStateChange(StateListener listener) {
        Objects.requireNonNull(listener, "listener");
        stateListeners.add(listener);
        return () -> stateListeners.remove(listener);
    }

    public ChatModel model() {
        return state.get().model();
    }

    public void setModel(ChatModel model) {
        updateState(s -> s.withModel(model));
    }

    public ThinkingLevel thinkingLevel() {
        return state.get().thinkingLevel();
    }

    public void setThinkingLevel(ThinkingLevel level) {
        updateState(s -> s.withThinkingLevel(level));
    }

    public String systemPrompt() {
        return state.get().systemPrompt();
    }

    public void setSystemPrompt(String systemPrompt) {
        updateState(s -> s.withSystemPrompt(systemPrompt));
    }

    public Set<String> activeToolNames() {
        Set<String> filter = state.get().activeTools();
        Set<String> active = new LinkedHashSet<>();
        for (AgentTool<?> t : agent.tools()) {
            AgentTool.Exposure exp = t.metadata().exposure();
            boolean visible = filter != null
                    ? (filter.contains(t.name()) && exp != AgentTool.Exposure.HIDDEN)
                    : exp.isModelVisible();
            if (visible) active.add(t.name());
        }
        return Set.copyOf(active);
    }

    public void setActiveTools(Collection<String> toolNames) {
        updateState(s -> s.withActiveTools(toolNames));
    }

    public List<Message> messages() {
        return history.snapshot();
    }

    public boolean isRunning() {
        return activeRun.get() != null;
    }

    public RuntimeState runtimeState() {
        Run current = activeRun.get();
        return current != null
                ? current.runtimeState(lastError.get())
                : new RuntimeState(false, null, Set.of(), lastError.get());
    }

    public SignalBus signals() {
        return signalBus;
    }

    public void steer(String text) {
        steer(Message.user(text));
    }

    public void steer(Message message) {
        steering.add(message);
    }

    public void followUp(String text) {
        followUp(Message.user(text));
    }

    public void followUp(Message message) {
        followUp.add(message);
    }

    public void clearSteeringQueue() {
        steering.clear();
    }

    public void clearFollowUpQueue() {
        followUp.clear();
    }

    public void clearAllQueues() {
        steering.clear();
        followUp.clear();
    }

    public boolean hasQueuedMessages() {
        return !steering.isEmpty() || !followUp.isEmpty();
    }

    public List<Message> peekQueuedMessages() {
        List<Message> steered = steering.peek();
        return !steered.isEmpty() ? steered : followUp.peek();
    }

    public AgentSession steeringMode(QueueMode m) {
        steering.mode(m);
        return this;
    }

    public AgentSession followUpMode(QueueMode m) {
        followUp.mode(m);
        return this;
    }

    public void abort() {
        Run current = activeRun.get();
        if (current != null) current.abort();
    }

    public void waitForIdle() {
        Run current = activeRun.get();
        if (current != null) current.awaitDone();
    }

    /** Resets conversation history and queues unless vetoed by a {@code SessionInterceptor}. */
    public boolean reset() {
        stateLock.lock();
        try {
            ensureOpen();
            if (isRunning()) throw new IllegalStateException("AgentSession is running; wait for idle before resetting");
        } finally {
            stateLock.unlock();
        }
        if (!history.reset()) return false;
        clearAllQueues();
        lastError.set(null);
        return true;
    }

    public Subscription subscribe(Consumer<AgentEvent> listener) {
        AgentEvent.Listener safe = AgentEvent.Listener.safe(Objects.requireNonNull(listener, "listener"));
        listeners.add(safe);
        return () -> listeners.remove(safe);
    }

    public AgentSession forkInMemory() {
        return forkInMemory(UUID.randomUUID().toString());
    }

    public AgentSession forkInMemory(String newSessionId) {
        ensureOpen();
        return agent.newSession(newSessionId, History.inMemory(messages()), state.get())
                .steeringMode(steering.mode)
                .followUpMode(followUp.mode);
    }

    public AgentResponse resume() {
        return runWithConfig(Run.Config.EMPTY, null, false);
    }

    @Override
    public AgentStream stream(List<Message> input) {
        List<Message> snap = List.copyOf(Objects.requireNonNull(input, "input"));
        return new AgentStream(() -> !activeToolNames().isEmpty(), config -> runWithConfig(config, snap, false));
    }

    AgentResponse runWithConfig(Run.Config config, List<Message> input, boolean skipInitialSteeringPoll) {
        ensureOpen();
        Run run = new Run(this, config);
        if (!activeRun.compareAndSet(null, run)) {
            run.finish();
            throw new IllegalStateException("AgentSession is already running");
        }
        if (closed.get()) {
            activeRun.compareAndSet(run, null);
            run.finish();
            throw new IllegalStateException("AgentSession is closed");
        }
        lastError.set(null);
        try {
            List<Message> effectiveInput = input;
            boolean skipSteering = skipInitialSteeringPoll;
            if (effectiveInput == null) {
                List<Message> current = history.snapshot();
                if (current.isEmpty() || current.stream().allMatch(Message.System.class::isInstance)) {
                    throw new IllegalStateException("No messages to continue from");
                }
                effectiveInput = List.of();
                if (current.getLast() instanceof Message.Assistant) {
                    List<Message> queuedSteering = steering.drain();
                    if (!queuedSteering.isEmpty()) {
                        effectiveInput = queuedSteering;
                        skipSteering = true;
                    } else {
                        List<Message> queuedFollowUp = followUp.drain();
                        if (!queuedFollowUp.isEmpty()) {
                            effectiveInput = queuedFollowUp;
                        } else {
                            throw new IllegalStateException("Cannot continue from message role: assistant");
                        }
                    }
                }
            }
            return run.execute(effectiveInput, skipSteering);
        } catch (RuntimeException | Error error) {
            lastError.set(error);
            throw error;
        } finally {
            activeRun.compareAndSet(run, null);
            run.finish();
        }
    }

    History history() {
        return history;
    }

    List<Message> drainSteering() {
        return steering.drain();
    }

    List<Message> drainFollowUp() {
        return followUp.drain();
    }

    void emit(AgentEvent event) {
        if (event == null) return;
        agent.events().accept(event);
        for (AgentEvent.Listener listener : listeners) listener.accept(event);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("AgentSession is closed");
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Run current = activeRun.get();
        if (current != null) {
            current.abort();
            if (Thread.currentThread() != current.thread()) current.awaitDone();
        }
        signalBus.close();
        listeners.clear();
        stateListeners.clear();
        history.onClose();
    }

    private static final class MessageQueue {
        private final ConcurrentLinkedQueue<Message> queue = new ConcurrentLinkedQueue<>();
        private volatile QueueMode mode = QueueMode.ONE_AT_A_TIME;

        void mode(QueueMode mode) {
            this.mode = Objects.requireNonNull(mode, "mode");
        }

        void add(Message message) {
            queue.add(Objects.requireNonNull(message, "message"));
        }

        boolean isEmpty() {
            return queue.isEmpty();
        }

        List<Message> peek() {
            if (queue.isEmpty()) return List.of();
            if (mode == QueueMode.ONE_AT_A_TIME) {
                Message first = queue.peek();
                return first == null ? List.of() : List.of(first);
            }
            return List.copyOf(queue);
        }

        List<Message> drain() {
            if (mode == QueueMode.ONE_AT_A_TIME) {
                Message m = queue.poll();
                return m == null ? List.of() : List.of(m);
            }
            List<Message> out = new ArrayList<>();
            for (Message m; (m = queue.poll()) != null; ) out.add(m);
            return out;
        }

        void clear() {
            queue.clear();
        }
    }
}
