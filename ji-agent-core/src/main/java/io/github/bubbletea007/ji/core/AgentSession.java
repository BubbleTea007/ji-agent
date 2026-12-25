package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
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
 * {@link History} persistence SPI, a single immutable {@link SessionState} source of truth, a
 * sealed atomic lifecycle gate, and symmetric {@link #resume()} / {@link #resume(ResumeInput)}
 * durable continuation handles.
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

    /** Read-only classification of a recoverable session state. */
    public enum PendingPhase {
        SUSPENDED,
        INTERRUPTED
    }

    /** One tool call that still needs an external result or an approval decision. */
    public record PendingToolCall(String toolCallId, String toolName, Map<String, Object> arguments) {
        public PendingToolCall {
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            toolName = Objects.requireNonNull(toolName, "toolName");
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        }
    }

    /** Read-only recovery plan derived from the session log and latest checkpoint. */
    public record PendingExecution(
            PendingPhase phase,
            String logicalRunId,
            String leafId,
            int turn,
            int handoffs,
            Map<UsageKey, Usage> runUsageByKey,
            List<PendingToolCall> toolCalls,
            Map<String, Approval.Decision> approvalDecisions) {
        public PendingExecution {
            phase = Objects.requireNonNull(phase, "phase");
            runUsageByKey = runUsageByKey == null ? Map.of() : Map.copyOf(runUsageByKey);
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            approvalDecisions = approvalDecisions == null ? Map.of() : Map.copyOf(approvalDecisions);
        }
    }

    /** Caller-supplied external results and approval decisions for a suspended run. */
    public record ResumeInput(List<Message.ToolResult> toolResults, Map<String, Approval.Decision> decisions) {
        public ResumeInput {
            toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
            decisions = decisions == null ? Map.of() : Map.copyOf(decisions);
        }

        public static ResumeInput empty() {
            return new ResumeInput(List.of(), Map.of());
        }

        public static ResumeInput approve(String toolCallId) {
            return new ResumeInput(
                    List.of(), Map.of(Objects.requireNonNull(toolCallId, "toolCallId"), Approval.Decision.approved()));
        }

        public static ResumeInput approve(String toolCallId, Map<String, Object> modifiedArguments) {
            return new ResumeInput(
                    List.of(),
                    Map.of(
                            Objects.requireNonNull(toolCallId, "toolCallId"),
                            Approval.Decision.approved(modifiedArguments)));
        }

        public static ResumeInput deny(String toolCallId, String reason) {
            return new ResumeInput(
                    List.of(),
                    Map.of(Objects.requireNonNull(toolCallId, "toolCallId"), Approval.Decision.denied(reason)));
        }

        public static ResumeInput denyAndTerminate(String toolCallId, String reason) {
            return new ResumeInput(
                    List.of(),
                    Map.of(
                            Objects.requireNonNull(toolCallId, "toolCallId"),
                            Approval.Decision.deniedAndTerminate(reason)));
        }

        public static ResumeInput decisions(Map<String, Approval.Decision> decisions) {
            return new ResumeInput(List.of(), decisions);
        }

        public static ResumeInput toolResults(List<Message.ToolResult> toolResults) {
            return new ResumeInput(toolResults, Map.of());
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

        default Optional<List<Message>> compact(Compaction.Request request, Supplier<Compaction> summarizer) {
            Compaction c = Objects.requireNonNull(summarizer, "summarizer").get();
            return c == null ? Optional.empty() : compact(c);
        }

        default void persistState(SessionState state) {}

        default void appendUsage(String source, String provider, String modelId, Usage usage) {}

        default boolean supportsCheckpoint() {
            return false;
        }

        default SessionCheckpoint.View checkpointView() {
            return SessionCheckpoint.View.fromMessages(snapshot());
        }

        default Optional<String> appendCheckpoint(String expectedLeafId, SessionCheckpoint checkpoint) {
            return appendCheckpoint(expectedLeafId, checkpoint, List.of());
        }

        default Optional<String> appendCheckpoint(
                String expectedLeafId, SessionCheckpoint checkpoint, List<Message.ToolResult> toolResults) {
            throw new UnsupportedOperationException("History does not support checkpoints");
        }

        default boolean reset() {
            return true;
        }

        default boolean reset(SessionState nextState) {
            return reset();
        }

        default <T> T withLock(Supplier<T> action) {
            return action.get();
        }

        default void onClose() {}

        default void onEvict() {
            onClose();
        }

        static History inMemory(List<Message> initial) {
            ReentrantLock lock = new ReentrantLock();
            List<Message> store = new ArrayList<>();
            if (initial != null) store.addAll(initial);
            return new History() {
                @Override
                public List<Message> snapshot() {
                    lock.lock();
                    try {
                        return List.copyOf(store);
                    } finally {
                        lock.unlock();
                    }
                }

                @Override
                public void append(Message message) {
                    lock.lock();
                    try {
                        store.add(message);
                    } finally {
                        lock.unlock();
                    }
                }

                @Override
                public Optional<List<Message>> compact(Compaction compaction) {
                    lock.lock();
                    try {
                        List<Message> next =
                                Objects.requireNonNull(compaction, "compaction").applyTo(store);
                        store.clear();
                        store.addAll(next);
                        return Optional.of(next);
                    } finally {
                        lock.unlock();
                    }
                }

                @Override
                public boolean reset() {
                    lock.lock();
                    try {
                        store.clear();
                        return true;
                    } finally {
                        lock.unlock();
                    }
                }
            };
        }
    }

    private sealed interface Lifecycle permits Lifecycle.Idle, Lifecycle.Running, Lifecycle.Mutating, Lifecycle.Closed {
        record Idle() implements Lifecycle {}

        record Running(Run run) implements Lifecycle {}

        record Mutating(Thread thread, CompletableFuture<Void> done) implements Lifecycle {}

        record Closed() implements Lifecycle {}
    }

    private static final Lifecycle IDLE = new Lifecycle.Idle();
    private static final Lifecycle CLOSED = new Lifecycle.Closed();

    private final Agent initialAgent;
    private final AtomicReference<Agent> currentAgent;
    private final AtomicReference<UnaryOperator<List<Message>>> historyViewFilter = new AtomicReference<>();
    private final String id;
    private final History history;
    private final MessageQueue steering = new MessageQueue();
    private final MessageQueue followUp = new MessageQueue();
    private final CopyOnWriteArrayList<AgentEvent.Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicReference<SessionState> state;
    private final AtomicReference<Lifecycle> lifecycle = new AtomicReference<>(IDLE);
    private final AtomicReference<Throwable> lastError = new AtomicReference<>();

    AgentSession(Agent agent, String id, History history, SessionState initialState) {
        this.initialAgent = Objects.requireNonNull(agent, "agent");
        this.currentAgent = new AtomicReference<>(initialAgent);
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        this.history = Objects.requireNonNull(history, "history");
        this.state = new AtomicReference<>(initialState != null ? initialState : SessionState.fromAgent(agent));
    }

    public String id() {
        return id;
    }

    /** Returns the currently active {@link Agent} (may change after a {@link Handoff}). */
    public Agent agent() {
        return currentAgent.get();
    }

    /** Returns the initial entry {@link Agent} this session started with. */
    public Agent initialAgent() {
        return initialAgent;
    }

    public SessionState state() {
        return state.get();
    }

    public void setState(SessionState next) {
        Objects.requireNonNull(next, "next");
        updateState(ignored -> next);
    }

    public void updateState(UnaryOperator<SessionState> updater) {
        Objects.requireNonNull(updater, "updater");
        SessionState[] transition = history.withLock(() -> {
            stateLock.lock();
            try {
                ensureOpen();
                SessionState previous = state.get();
                SessionState next = Objects.requireNonNull(updater.apply(previous), "next");
                if (previous.equals(next)) return null;
                history.persistState(next);
                state.set(next);
                return new SessionState[] {previous, next};
            } finally {
                stateLock.unlock();
            }
        });
        if (transition != null) notifyStateListeners(transition[0], transition[1]);
    }

    private void notifyStateListeners(SessionState previous, SessionState next) {
        for (StateListener listener : stateListeners) {
            try {
                listener.onStateChanged(previous, next);
            } catch (RuntimeException e) {
                currentAgent.get().reportError(e);
            }
        }
    }

    public void restoreState(SessionState restored) {
        restoreState(restored, null);
    }

    public void restoreState(SessionState restored, Agent restoredAgent) {
        Objects.requireNonNull(restored, "restored");
        stateLock.lock();
        try {
            ensureOpen();
            if (restoredAgent != null) {
                currentAgent.set(restoredAgent);
                historyViewFilter.set(null);
            }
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
        Set<String> active = new LinkedHashSet<>();
        active.addAll(ToolCatalog.resolve(
                        currentAgent.get().tools(), List.of(), state.get().activeTools())
                .modelTools()
                .keySet());
        return Set.copyOf(active);
    }

    public void setActiveTools(Collection<String> toolNames) {
        updateState(s -> s.withActiveTools(toolNames));
    }

    public List<Message> messages() {
        return history.snapshot();
    }

    public boolean isRunning() {
        return lifecycle.get() instanceof Lifecycle.Running;
    }

    private Run currentRun() {
        return lifecycle.get() instanceof Lifecycle.Running(var run) ? run : null;
    }

    public RuntimeState runtimeState() {
        Run current = currentRun();
        return current != null
                ? current.runtimeState(lastError.get())
                : new RuntimeState(false, null, Set.of(), lastError.get());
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

    public QueueMode steeringMode() {
        return steering.mode;
    }

    public void setSteeringMode(QueueMode m) {
        steering.mode(m);
    }

    public QueueMode followUpMode() {
        return followUp.mode;
    }

    public void setFollowUpMode(QueueMode m) {
        followUp.mode(m);
    }

    public void abort() {
        Run current = currentRun();
        if (current != null) current.abort();
    }

    /**
     * Waits until the session is idle or closed. Returns immediately when invoked from the thread
     * that owns the active run or exclusive-access section to avoid self-deadlock.
     */
    public void waitForIdle() {
        while (true) {
            Lifecycle current = lifecycle.get();
            if (current instanceof Lifecycle.Running(var run)) {
                if (Thread.currentThread() == run.thread()) return;
                run.awaitDone();
            } else if (current instanceof Lifecycle.Mutating(var ownerThread, var done)) {
                if (Thread.currentThread() == ownerThread) return;
                done.join();
            } else {
                return;
            }
        }
    }

    /**
     * Runs {@code action} exclusively while this session is idle (preventing concurrent runs from
     * starting during {@code fork}, {@code compact}, or {@code reset}).
     */
    public <T> T withExclusiveAccess(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        Lifecycle.Mutating mutating = new Lifecycle.Mutating(Thread.currentThread(), new CompletableFuture<>());
        if (!lifecycle.compareAndSet(IDLE, mutating)) {
            Lifecycle current = lifecycle.get();
            if (current == CLOSED) throw new IllegalStateException("AgentSession is closed");
            throw new IllegalStateException("AgentSession is already running or mutating");
        }
        try {
            return action.get();
        } finally {
            lifecycle.compareAndSet(mutating, IDLE);
            mutating.done().complete(null);
        }
    }

    /** Resets conversation history, queues, and restores control back to {@link #initialAgent()}. */
    public boolean reset() {
        return withExclusiveAccess(() -> {
            SessionState resetTargetState =
                    currentAgent.get() != initialAgent ? SessionState.fromAgent(initialAgent) : state.get();
            if (!history.reset(resetTargetState)) return false;
            clearAllQueues();
            lastError.set(null);
            historyViewFilter.set(null);
            SessionState[] transition = history.withLock(() -> {
                stateLock.lock();
                try {
                    if (currentAgent.getAndSet(initialAgent) != initialAgent) {
                        SessionState previous = state.get();
                        SessionState next = SessionState.fromAgent(initialAgent);
                        state.set(next);
                        return previous.equals(next) ? null : new SessionState[] {previous, next};
                    }
                    return null;
                } finally {
                    stateLock.unlock();
                }
            });
            if (transition != null) notifyStateListeners(transition[0], transition[1]);
            return true;
        });
    }

    public Subscription subscribe(Consumer<AgentEvent> listener) {
        AgentEvent.Listener safe = AgentEvent.Listener.safe(
                Objects.requireNonNull(listener, "listener"),
                err -> currentAgent.get().reportError(err));
        listeners.add(safe);
        return () -> listeners.remove(safe);
    }

    public AgentSession forkInMemory() {
        return forkInMemory(UUID.randomUUID().toString());
    }

    public AgentSession forkInMemory(String newSessionId) {
        ensureOpen();
        AgentSession forked = currentAgent.get().newSession(newSessionId, History.inMemory(messages()), state.get());
        forked.setSteeringMode(steering.mode);
        forked.setFollowUpMode(followUp.mode);
        return forked;
    }

    /** Returns empty for a cleanly finished session, or the recoverable state when suspended/interrupted. */
    public Optional<PendingExecution> pendingExecution() {
        ensureOpen();
        return SessionRecovery.pendingExecution(history);
    }

    /**
     * Returns a lazy one-shot {@link AgentStream} that resumes queued messages (when idle with
     * queued steering/follow-up) or recovers an {@code INTERRUPTED} run upon {@code complete()}.
     * Performs pure read-only validation without mutating the session store until execution starts.
     */
    public AgentStream resume() {
        ensureIdle();
        return SessionRecovery.resumeOrRecover(this);
    }

    /**
     * Returns a lazy one-shot {@link AgentStream} that submits caller-supplied external tool
     * results and approval decisions for a {@code SUSPENDED} checkpoint upon {@code complete()}.
     * Performs pure read-only validation without mutating the session store until execution starts.
     */
    public AgentStream resume(ResumeInput input) {
        Objects.requireNonNull(input, "input");
        ensureIdle();
        return SessionRecovery.resumeSuspended(this, input);
    }

    @Override
    public AgentStream stream(List<Message> input) {
        List<Message> snap = List.copyOf(Objects.requireNonNull(input, "input"));
        return new AgentStream(
                () -> !activeToolNames().isEmpty(),
                currentAgent.get().executor(),
                config -> runWithConfig(config, snap, false));
    }

    AgentResponse runWithConfig(Run.Config config, List<Message> input, boolean skipInitialSteeringPoll) {
        return runWithConfig(config, input, skipInitialSteeringPoll, null);
    }

    AgentResponse runWithConfig(
            Run.Config config,
            List<Message> input,
            boolean skipInitialSteeringPoll,
            SessionRecovery.PendingClaim pendingClaim) {
        ensureOpen();
        Run run = new Run(this, config);
        Lifecycle running = new Lifecycle.Running(run);
        if (!lifecycle.compareAndSet(IDLE, running)) {
            run.finish();
            if (lifecycle.get() == CLOSED) throw new IllegalStateException("AgentSession is closed");
            throw new IllegalStateException("AgentSession is already running");
        }
        lastError.set(null);
        try {
            if (pendingClaim != null) {
                pendingClaim.apply(history);
            }
            List<Message> effectiveInput = input;
            boolean skipSteering = skipInitialSteeringPoll;
            if (config.resumeFrom() == null) {
                SessionCheckpoint.View view = history.checkpointView();
                if (input != null) {
                    RunRecovery.State state = RunRecovery.state(view);
                    if (state != RunRecovery.State.IDLE) throw SessionRecovery.pendingStateError(state);
                } else {
                    switch (RunRecovery.resumeMode(view)) {
                        case REJECT -> throw SessionRecovery.resumeRejected(view);
                        case DIRECT -> effectiveInput = List.of();
                        case DRAIN_QUEUED -> {
                            List<Message> queuedSteering = steering.drain();
                            if (!queuedSteering.isEmpty()) {
                                effectiveInput = queuedSteering;
                                skipSteering = true;
                            } else {
                                List<Message> queuedFollowUp = followUp.drain();
                                if (!queuedFollowUp.isEmpty()) {
                                    effectiveInput = queuedFollowUp;
                                } else {
                                    throw SessionRecovery.resumeRejected(view);
                                }
                            }
                        }
                    }
                }
            }
            return run.execute(effectiveInput, skipSteering);
        } catch (RuntimeException | Error error) {
            lastError.set(error);
            throw error;
        } finally {
            lifecycle.compareAndSet(running, IDLE);
            run.finish();
        }
    }

    History history() {
        return history;
    }

    List<Message> visibleHistory() {
        return filterHistory(history.snapshot());
    }

    List<Message> filterHistory(List<Message> base) {
        UnaryOperator<List<Message>> filter = historyViewFilter.get();
        if (filter == null) return base;
        List<Message> filtered = filter.apply(base);
        return filtered == null ? base : List.copyOf(filtered);
    }

    void switchAgent(Agent target, String agentKey, UnaryOperator<List<Message>> inputFilter) {
        Objects.requireNonNull(target, "target");
        String persistedKey = (target == initialAgent) ? null : agentKey;
        SessionState next = SessionState.fromAgent(target).withActiveAgent(persistedKey);
        SessionState[] transition = history.withLock(() -> {
            stateLock.lock();
            try {
                ensureOpen();
                SessionState previous = state.get();
                if (!previous.equals(next)) {
                    history.persistState(next);
                }
                currentAgent.set(target);
                historyViewFilter.set(inputFilter);
                state.set(next);
                return previous.equals(next) ? null : new SessionState[] {previous, next};
            } finally {
                stateLock.unlock();
            }
        });
        if (transition != null) notifyStateListeners(transition[0], transition[1]);
    }

    boolean hasPendingSteering() {
        return !steering.isEmpty();
    }

    List<Message> drainSteering() {
        return steering.drain();
    }

    List<Message> drainFollowUp() {
        return followUp.drain();
    }

    void emit(AgentEvent event) {
        if (event == null) return;
        currentAgent.get().events().accept(event);
        for (AgentEvent.Listener listener : listeners) listener.accept(event);
    }

    private void ensureOpen() {
        if (lifecycle.get() == CLOSED) throw new IllegalStateException("AgentSession is closed");
    }

    private void ensureIdle() {
        Lifecycle current = lifecycle.get();
        if (current == CLOSED) throw new IllegalStateException("AgentSession is closed");
        if (current != IDLE) throw new IllegalStateException("AgentSession is already running or mutating");
    }

    @Override
    public void close() {
        Lifecycle previous = lifecycle.getAndSet(CLOSED);
        if (previous == CLOSED) return;
        if (previous instanceof Lifecycle.Running(var run)) {
            run.abort();
            if (Thread.currentThread() != run.thread()) run.awaitDone();
        } else if (previous instanceof Lifecycle.Mutating(var ownerThread, var done)) {
            if (Thread.currentThread() != ownerThread) done.join();
        }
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
