package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Stateful multi-turn conversation session bound to an immutable {@link Agent}, backed by a unified
 * {@link History} persistence SPI, a single immutable {@link SessionState} source of truth, and
 * native sticky peer-to-peer {@link Handoff} support.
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
        CLAIMED,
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

    /** Read-only recovery plan derived from the tree and the latest checkpoint. */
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

        /**
         * Whether this history can persist durable checkpoints. Only histories backed by a store
         * with conditional append support may return {@code true}; in-memory histories must not.
         */
        default boolean supportsCheckpoint() {
            return false;
        }

        /**
         * Persists a handoff control-plane marker so {@code maxHandoffs} survives a crash.
         * Implementations returning {@code true} from {@link #supportsCheckpoint()} must override
         * this method; the default is fail-closed for them.
         */
        default void recordHandoff(String targetAgentKey, String toolName, String reason, int count) {
            if (supportsCheckpoint()) {
                throw new UnsupportedOperationException("History supporting checkpoints must implement recordHandoff");
            }
        }

        /**
         * Persists a tool-level termination marker so a resumed run does not re-enter the model loop.
         * Implementations returning {@code true} from {@link #supportsCheckpoint()} must override
         * this method; the default is fail-closed for them.
         */
        default void recordTermination(String toolCallId) {
            if (supportsCheckpoint()) {
                throw new UnsupportedOperationException(
                        "History supporting checkpoints must implement recordTermination");
            }
        }

        /**
         * Single-lock read of the leaf, the latest durable checkpoint, the projected messages after
         * it, and the tree-derived handoff/termination facts. The default is a checkpoint-less view.
         */
        default SessionCheckpoint.View checkpointView() {
            return new SessionCheckpoint.View(null, null, snapshot(), 0, false, false, null);
        }

        /**
         * Atomically appends a checkpoint only when {@code expectedLeafId} is still the current leaf.
         *
         * @return the id of the last appended entry when written, or {@link Optional#empty()} when
         *     the expected leaf is stale
         * @throws UnsupportedOperationException when checkpointing is not supported
         */
        default Optional<String> appendCheckpoint(String expectedLeafId, SessionCheckpoint checkpoint) {
            return appendCheckpoint(expectedLeafId, checkpoint, List.of(), null);
        }

        /**
         * Atomically appends a checkpoint and externally completed tool results in one conditional
         * batch. Conditional-capable histories should override the state-aware overload.
         */
        default Optional<String> appendCheckpoint(
                String expectedLeafId, SessionCheckpoint checkpoint, List<Message.ToolResult> toolResults) {
            return appendCheckpoint(expectedLeafId, checkpoint, toolResults, null);
        }

        /**
         * Atomically appends an optional state snapshot, the checkpoint, and externally completed
         * tool results in one conditional batch.
         *
         * @return the id of the last appended entry when written, or {@link Optional#empty()} when
         *     the expected leaf is stale
         * @throws UnsupportedOperationException when checkpointing is not supported
         */
        default Optional<String> appendCheckpoint(
                String expectedLeafId,
                SessionCheckpoint checkpoint,
                List<Message.ToolResult> toolResults,
                SessionState.Snapshot stateSnapshot) {
            throw new UnsupportedOperationException("History does not support checkpoints");
        }

        default boolean reset() {
            return true;
        }

        default boolean reset(SessionState nextState) {
            return reset();
        }

        /**
         * Runs {@code action} under the backing store/log's per-session lock (if any), establishing
         * a single global lock order ({@code history lock -> stateLock}) with branch navigation.
         */
        default <T> T withLock(Supplier<T> action) {
            return action.get();
        }

        default void onClose() {}

        /** Releases the session without a user-visible close; defaults to {@link #onClose()}. */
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

    private final Agent initialAgent;
    private final AtomicReference<Agent> currentAgent;
    private final AtomicReference<UnaryOperator<List<Message>>> historyViewFilter = new AtomicReference<>();
    private final String id;
    private final History history;
    private final MessageQueue steering = new MessageQueue();
    private final MessageQueue followUp = new MessageQueue();
    private final CopyOnWriteArrayList<AgentEvent.Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final SignalBus signalBus = new SignalBus();
    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicReference<SessionState> state;
    private static final Object IDLE = new Object();
    private static final Object CLOSED = new Object();
    private final AtomicReference<Object> lifecycle = new AtomicReference<>(IDLE);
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
        Set<String> filter = state.get().activeTools();
        Set<String> active = new LinkedHashSet<>();
        for (AgentTool<?> t : currentAgent.get().tools()) {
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
        return lifecycle.get() instanceof Run;
    }

    private Run currentRun() {
        Object current = lifecycle.get();
        return current instanceof Run run ? run : null;
    }

    public RuntimeState runtimeState() {
        Run current = currentRun();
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
        Run current = currentRun();
        if (current != null) current.abort();
    }

    public void waitForIdle() {
        Run current = currentRun();
        if (current != null) current.awaitDone();
    }

    /** Resets conversation history, queues, and restores control back to {@link #initialAgent()}. */
    public boolean reset() {
        SessionState resetTargetState;
        stateLock.lock();
        try {
            ensureOpen();
            if (isRunning()) throw new IllegalStateException("AgentSession is running; wait for idle before resetting");
            resetTargetState = currentAgent.get() != initialAgent ? SessionState.fromAgent(initialAgent) : state.get();
        } finally {
            stateLock.unlock();
        }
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
        return currentAgent
                .get()
                .newSession(newSessionId, History.inMemory(messages()), state.get())
                .steeringMode(steering.mode)
                .followUpMode(followUp.mode);
    }

    public AgentResponse resume() {
        return runWithConfig(Run.Config.EMPTY, null, false);
    }

    /**
     * Returns empty for a cleanly finished session or an intentionally non-checkpointed
     * continuation after COMPLETED. Such a continuation is not reported as pending and may be
     * continued with {@code run()/resume()}.
     */
    public Optional<PendingExecution> pendingExecution() {
        ensureOpen();
        SessionCheckpoint.View view = history.checkpointView();
        List<Content.ToolCall> unpaired = unpairedToolCalls(history.snapshot());
        SessionCheckpoint checkpoint = view.checkpoint();
        boolean dirtyCompleted = checkpoint != null
                && checkpoint.phase() == SessionCheckpoint.Phase.COMPLETED
                && (!unpaired.isEmpty() || view.terminatedAfterAssistant() || view.handoffPending());
        if (checkpoint != null) {
            if (checkpoint.phase() == SessionCheckpoint.Phase.COMPLETED) {
                if (!dirtyCompleted) return Optional.empty();
            } else {
                PendingPhase phase = checkpoint.phase() == SessionCheckpoint.Phase.SUSPENDED
                        ? PendingPhase.SUSPENDED
                        : PendingPhase.CLAIMED;
                return Optional.of(pending(phase, checkpoint, view, unpaired));
            }
        }
        if (checkpoint == null && unpaired.isEmpty() && !view.terminatedAfterAssistant() && !view.handoffPending()) {
            return Optional.empty();
        }
        return Optional.of(new PendingExecution(
                PendingPhase.INTERRUPTED,
                null,
                view.leafId(),
                view.recoveredTurn(),
                view.recoveredHandoffs(),
                view.recoveredUsage(),
                pendingToolCalls(unpaired),
                Map.of()));
    }

    /**
     * Claims a {@link SessionCheckpoint.Phase#SUSPENDED} checkpoint and atomically appends the
     * caller's decisions, externally completed tool results, and any skipped result required by a
     * terminating decision. When the suspended batch was already terminated before the checkpoint
     * (including a checkpoint that hides an earlier {@code ji.terminate}), the batch is closed
     * directly with a {@code COMPLETED} checkpoint and a terminal stream instead of claiming it.
     * A pending handoff cannot coexist with a suspended checkpoint under the run state machine, so
     * this path never needs to persist a resolved handoff state. Results for calls outside the
     * current unpaired set are ignored; a result and a {@link Approval.Decision.Denied} for the same
     * call are rejected as conflicting input. The returned continuation stream's leaf check is a
     * local stale-stream guard, not a cross-host execution lease.
     */
    public AgentStream submitActions(ResumeInput input) {
        Objects.requireNonNull(input, "input");
        ensureOpen();
        ensureIdle();
        ensureCheckpointSupport();
        SessionCheckpoint.View view = history.checkpointView();
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint == null || checkpoint.phase() != SessionCheckpoint.Phase.SUSPENDED) {
            throw new JiException(JiException.Code.SESSION, "No suspended checkpoint to submit actions for");
        }
        Map<String, Approval.Decision> merged = new LinkedHashMap<>(checkpoint.approvalDecisions());
        merged.putAll(input.decisions());
        List<Content.ToolCall> unpairedBefore = unpairedToolCalls(history.snapshot());

        if (view.terminatedAfterAssistant()) {
            SessionCheckpoint completed = withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.COMPLETED, view)
                    .withDecisions(merged);
            List<Message.ToolResult> skipped = skippedResults(unpairedBefore, "Skipped after terminating tool result.");
            appendCheckpoint(view.leafId(), completed, skipped, null, "Checkpoint completion rejected: stale leaf");
            return terminalStream(completed);
        }

        Set<String> pendingIds = new HashSet<>();
        for (Content.ToolCall call : unpairedBefore) pendingIds.add(call.id());
        List<Message.ToolResult> newResults = new ArrayList<>();
        Set<String> accepted = new HashSet<>();
        for (Message.ToolResult result : input.toolResults()) {
            if (!pendingIds.contains(result.toolCallId()) || !accepted.add(result.toolCallId())) continue;
            if (merged.get(result.toolCallId()) instanceof Approval.Decision.Denied) {
                throw new IllegalArgumentException("Conflicting ResumeInput: toolCallId '" + result.toolCallId()
                        + "' has both a ToolResult and a Denied decision");
            }
            newResults.add(result);
        }
        Set<String> covered = new HashSet<>();
        for (Message.ToolResult result : newResults) covered.add(result.toolCallId());
        List<Content.ToolCall> remainingUnpaired = new ArrayList<>();
        for (Content.ToolCall call : unpairedBefore) {
            if (!covered.contains(call.id())) remainingUnpaired.add(call);
        }

        if (hasTerminatingDenial(remainingUnpaired, merged)) {
            List<Message.ToolResult> allResults = new ArrayList<>(newResults);
            allResults.addAll(denialSkippedResults(remainingUnpaired, merged));
            SessionCheckpoint completed = withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.COMPLETED, view)
                    .withDecisions(merged);
            appendCheckpoint(view.leafId(), completed, allResults, null, "Checkpoint completion rejected: stale leaf");
            return terminalStream(completed);
        }

        SessionCheckpoint claimed = withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.CLAIMED, view)
                .withDecisions(merged);
        String claimedLeafId =
                appendCheckpoint(view.leafId(), claimed, newResults, null, "Checkpoint claim rejected: stale leaf");
        return continuationStream(claimed, claimedLeafId);
    }

    /**
     * Reconciles a {@link SessionCheckpoint.Phase#CLAIMED} checkpoint or an interrupted tree.
     * Never accepts a {@code SUSPENDED} checkpoint (use {@link #submitActions(ResumeInput)}).
     * A {@code COMPLETED} checkpoint is accepted only when the tree has an unpaired tool call,
     * termination marker, or pending handoff; otherwise it is already finished.
     * A resolved pending handoff state and skipped terminal results are appended atomically with
     * the next checkpoint. The returned stream is one-shot and performs only a local leaf check,
     * not cross-host fencing.
     */
    public AgentStream recover() {
        ensureOpen();
        ensureIdle();
        ensureCheckpointSupport();
        SessionCheckpoint.View view = history.checkpointView();
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.SUSPENDED) {
            throw new JiException(JiException.Code.SESSION, "Suspended checkpoint requires submitActions()");
        }
        List<Content.ToolCall> unpaired = unpairedToolCalls(history.snapshot());
        boolean dirtyCompleted = checkpoint != null
                && checkpoint.phase() == SessionCheckpoint.Phase.COMPLETED
                && (!unpaired.isEmpty() || view.terminatedAfterAssistant() || view.handoffPending());
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.COMPLETED) {
            if (!dirtyCompleted) throw new JiException(JiException.Code.SESSION, "Checkpoint already completed");
            checkpoint = null;
        }
        Map<String, Approval.Decision> decisions = checkpoint == null ? Map.of() : checkpoint.approvalDecisions();
        SessionState.Snapshot pendingState = view.handoffPending() && view.pendingHandoffTarget() != null
                ? state.get().snapshot()
                : null;

        if (view.terminatedAfterAssistant()) {
            return completeTerminal(
                    checkpoint, pendingState, skippedResults(unpaired, "Skipped after terminating tool result."));
        }
        if (hasTerminatingDenial(unpaired, decisions)) {
            return completeTerminal(checkpoint, pendingState, denialSkippedResults(unpaired, decisions));
        }
        if (unpaired.isEmpty() && lastMessageIsFinalAssistant(history.snapshot())) {
            return completeTerminal(checkpoint, pendingState, List.of());
        }
        SessionCheckpoint active = checkpoint == null
                ? new SessionCheckpoint(
                        UUID.randomUUID().toString(),
                        SessionCheckpoint.Phase.CLAIMED,
                        view.recoveredTurn(),
                        view.recoveredHandoffs(),
                        view.recoveredUsage(),
                        Map.of(),
                        Map.of())
                : withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.CLAIMED, view);
        String claimedLeafId = appendCheckpoint(
                view.leafId(), active, List.of(), pendingState, "Checkpoint claim rejected: stale leaf");
        return continuationStream(active, claimedLeafId);
    }

    private String appendCheckpoint(
            String leafId,
            SessionCheckpoint checkpoint,
            List<Message.ToolResult> results,
            SessionState.Snapshot stateSnapshot,
            String staleMessage) {
        try {
            return history.appendCheckpoint(leafId, checkpoint, results, stateSnapshot)
                    .orElseThrow(() -> new JiException(JiException.Code.SESSION, staleMessage));
        } catch (UnsupportedOperationException e) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "History does not support checkpoints", e);
        }
    }

    private static List<Message.ToolResult> skippedResults(List<Content.ToolCall> calls, String reason) {
        List<Message.ToolResult> results = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) {
            results.add(Message.toolResult(call.id(), call.name(), reason, true));
        }
        return results;
    }

    private static List<Message.ToolResult> denialSkippedResults(
            List<Content.ToolCall> calls, Map<String, Approval.Decision> decisions) {
        List<Message.ToolResult> results = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) {
            Approval.Decision decision = decisions.get(call.id());
            String reason = decision instanceof Approval.Decision.Denied denied
                    ? denied.reason()
                    : "Skipped after terminating denial.";
            results.add(Message.toolResult(call.id(), call.name(), reason, true));
        }
        return results;
    }

    private void ensureCheckpointSupport() {
        if (!history.supportsCheckpoint()) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "This session's History does not support durable checkpoints");
        }
    }

    /**
     * Rejects a normal {@code run()/stream()/resume()} when the session still has a pending
     * checkpoint, unpaired tool calls, a termination marker, or an uncommitted handoff. Recovery
     * must go through {@link #submitActions(ResumeInput)} or {@link #recover()}.
     */
    private void rejectPendingState() {
        SessionCheckpoint.View view = history.checkpointView();
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint != null && checkpoint.phase() != SessionCheckpoint.Phase.COMPLETED) {
            throw new JiException(
                    JiException.Code.SESSION, "Session has a pending checkpoint; use submitActions() or recover()");
        }
        if (!unpairedToolCalls(history.snapshot()).isEmpty()) {
            throw new JiException(JiException.Code.SESSION, "Session has unpaired tool calls; use recover()");
        }
        if (view.terminatedAfterAssistant()) {
            throw new JiException(JiException.Code.SESSION, "Session has a pending termination; call recover()");
        }
        if (view.handoffPending()) {
            throw new JiException(
                    JiException.Code.SESSION,
                    "Session has a pending handoff; reopen via SessionManager or call recover()");
        }
    }

    private static PendingExecution pending(
            PendingPhase phase,
            SessionCheckpoint checkpoint,
            SessionCheckpoint.View view,
            List<Content.ToolCall> unpaired) {
        SessionCheckpoint recovered = withRecoveredProgress(checkpoint, checkpoint.phase(), view);
        return new PendingExecution(
                phase,
                checkpoint.logicalRunId(),
                view.leafId(),
                recovered.turn(),
                recovered.handoffs(),
                recovered.runUsageByKey(),
                pendingToolCalls(unpaired),
                checkpoint.approvalDecisions());
    }

    private static SessionCheckpoint withRecoveredProgress(
            SessionCheckpoint checkpoint, SessionCheckpoint.Phase phase, SessionCheckpoint.View view) {
        int turn = Math.max(checkpoint.turn(), view.recoveredTurn());
        int handoffs = Math.max(checkpoint.handoffs(), view.recoveredHandoffs());
        Map<UsageKey, Usage> usage =
                view.recoveredUsage().isEmpty() ? checkpoint.runUsageByKey() : view.recoveredUsage();
        return checkpoint.withPhase(phase).withProgress(turn, handoffs, usage);
    }

    private static List<PendingToolCall> pendingToolCalls(List<Content.ToolCall> calls) {
        List<PendingToolCall> out = new ArrayList<>(calls.size());
        for (Content.ToolCall call : calls) out.add(new PendingToolCall(call.id(), call.name(), call.arguments()));
        return List.copyOf(out);
    }

    static List<Content.ToolCall> unpairedToolCalls(List<Message> messages) {
        int lastAssistant = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.Assistant) {
                lastAssistant = i;
                break;
            }
        }
        if (lastAssistant < 0) return List.of();
        Message.Assistant assistant = (Message.Assistant) messages.get(lastAssistant);
        Set<String> results = new HashSet<>();
        for (int i = lastAssistant + 1; i < messages.size(); i++) {
            if (messages.get(i) instanceof Message.ToolResult result) results.add(result.toolCallId());
        }
        List<Content.ToolCall> pending = new ArrayList<>();
        for (Content.ToolCall call : assistant.toolCalls()) {
            if (!results.contains(call.id())) pending.add(call);
        }
        return List.copyOf(pending);
    }

    private static boolean lastMessageIsFinalAssistant(List<Message> messages) {
        if (messages.isEmpty()) return false;
        return messages.getLast() instanceof Message.Assistant assistant
                && assistant.toolCalls().isEmpty();
    }

    private static boolean hasTerminatingDenial(
            List<Content.ToolCall> unpaired, Map<String, Approval.Decision> decisions) {
        for (Content.ToolCall call : unpaired) {
            if (decisions.get(call.id()) instanceof Approval.Decision.Denied denied && denied.terminate()) {
                return true;
            }
        }
        return false;
    }

    private AgentStream completeTerminal(
            SessionCheckpoint checkpoint,
            SessionState.Snapshot pendingState,
            List<Message.ToolResult> terminalResults) {
        SessionCheckpoint.View current = history.checkpointView();
        SessionCheckpoint completed = checkpoint == null
                ? new SessionCheckpoint(
                        UUID.randomUUID().toString(),
                        SessionCheckpoint.Phase.COMPLETED,
                        current.recoveredTurn(),
                        current.recoveredHandoffs(),
                        current.recoveredUsage(),
                        Map.of(),
                        Map.of())
                : withRecoveredProgress(checkpoint, SessionCheckpoint.Phase.COMPLETED, current);
        appendCheckpoint(
                current.leafId(),
                completed,
                terminalResults,
                pendingState,
                "Checkpoint completion rejected: stale leaf");
        return terminalStream(completed);
    }

    private AgentStream terminalStream(SessionCheckpoint completed) {
        AtomicBoolean consumed = new AtomicBoolean();
        return new AgentStream(() -> false, currentAgent.get().executor(), config -> {
            if (!consumed.compareAndSet(false, true)) {
                throw new JiException(JiException.Code.SESSION, "AgentStream already consumed");
            }
            return terminalResponse(completed);
        });
    }

    private AgentResponse terminalResponse(SessionCheckpoint completed) {
        List<Message> messages = history.snapshot();
        Message.Assistant last = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Message.Assistant assistant) {
                last = assistant;
                break;
            }
        }
        return new AgentResponse(
                last,
                List.of(),
                messages,
                completed.totalRunUsage(),
                completed.turn(),
                Duration.ZERO,
                AgentResponse.Metrics.EMPTY,
                completed.logicalRunId(),
                completed.runUsageByKey(),
                false);
    }

    /**
     * Creates the one-shot continuation handle used by {@link #submitActions} and {@link #recover}.
     * The leaf check is a local stale-stream guard: it detects a later write through this
     * {@link History}, but is not a cross-host execution lease.
     */
    private AgentStream continuationStream(SessionCheckpoint checkpoint, String claimedLeafId) {
        AtomicBoolean consumed = new AtomicBoolean();
        return new AgentStream(
                        () -> !activeToolNames().isEmpty(), currentAgent.get().executor(), config -> {
                            if (!consumed.compareAndSet(false, true)) {
                                throw new JiException(JiException.Code.SESSION, "AgentStream already consumed");
                            }
                            if (!Objects.equals(history.checkpointView().leafId(), claimedLeafId)) {
                                throw new JiException(
                                        JiException.Code.SESSION,
                                        "Checkpoint claim is stale; reopen or recover the session");
                            }
                            return runWithConfig(config, List.of(), false);
                        })
                .resumeFrom(checkpoint);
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
        ensureOpen();
        if (config.resumeFrom() == null) {
            rejectPendingState();
        }
        Run run = new Run(this, config);
        if (!lifecycle.compareAndSet(IDLE, run)) {
            run.finish();
            if (lifecycle.get() == CLOSED) throw new IllegalStateException("AgentSession is closed");
            throw new IllegalStateException("AgentSession is already running");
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
            lifecycle.compareAndSet(run, IDLE);
            run.finish();
        }
    }

    History history() {
        return history;
    }

    List<Message> visibleHistory() {
        List<Message> base = history.snapshot();
        UnaryOperator<List<Message>> filter = historyViewFilter.get();
        if (filter == null) return base;
        List<Message> filtered = filter.apply(base);
        return filtered == null ? base : List.copyOf(filtered);
    }

    void switchAgent(Agent target, String agentKey, UnaryOperator<List<Message>> inputFilter) {
        Objects.requireNonNull(target, "target");
        currentAgent.set(target);
        historyViewFilter.set(inputFilter);
        String persistedKey = (target == initialAgent) ? null : agentKey;
        setState(SessionState.fromAgent(target).withActiveAgent(persistedKey));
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

    /**
     * Best-effort local fast-fail for state-mutating entry points. This is not cross-host fencing;
     * a concurrent run start can still race between this read and the lifecycle CAS.
     */
    private void ensureIdle() {
        if (isRunning()) throw new IllegalStateException("AgentSession is already running");
    }

    /**
     * Atomically evicts an idle session without emitting a user-visible {@code Closed} event.
     * Returns {@code false} when the session is running or already closed; an in-flight run is
     * never aborted. Memory is released only after the caller drops its reference to this session.
     * This method only performs the lifecycle CAS and {@link History#onEvict()}; only
     * {@code SessionManager} emits {@code SessionEvent.Evicted}, after releasing its stripe lock.
     */
    public boolean evictIfIdle() {
        if (!lifecycle.compareAndSet(IDLE, CLOSED)) return false;
        signalBus.close();
        listeners.clear();
        stateListeners.clear();
        history.onEvict();
        return true;
    }

    @Override
    public void close() {
        Object previous = lifecycle.getAndSet(CLOSED);
        if (previous == CLOSED) return;
        if (previous instanceof Run run) {
            run.abort();
            if (Thread.currentThread() != run.thread()) run.awaitDone();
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
