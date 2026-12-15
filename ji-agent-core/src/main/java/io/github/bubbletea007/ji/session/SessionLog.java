package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.UsageKey;

/**
 * Package-private persistence and concurrency coordinator wrapping a pure {@link SessionTree}
 * under a single virtual-thread-friendly {@link ReentrantLock} shared with {@link SessionManager}.
 * Never holds the lock across user interceptors or event listeners.
 */
final class SessionLog implements AgentSession.History {
    @FunctionalInterface
    interface EntryFactory {
        SessionEntry create(String id, String parentId, Instant timestamp);
    }

    private final String sessionId;
    private final SessionStore store;
    private final ReentrantLock lock;
    private final SessionTree tree;
    private final List<SessionInterceptor> interceptors;
    private final SessionEvent.Listener emit;
    private final Supplier<SessionState> stateSupplier;
    private final Runnable onClose;
    private final Runnable onEvict;
    private SessionHeader pendingHeader;

    SessionLog(
            String sessionId,
            SessionStore store,
            ReentrantLock lock,
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            List<SessionInterceptor> interceptors,
            SessionEvent.Listener emit,
            Supplier<SessionState> stateSupplier,
            Runnable onClose) {
        this(sessionId, store, lock, pendingHeader, initial, interceptors, emit, stateSupplier, onClose, null);
    }

    SessionLog(
            String sessionId,
            SessionStore store,
            ReentrantLock lock,
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            List<SessionInterceptor> interceptors,
            SessionEvent.Listener emit,
            Supplier<SessionState> stateSupplier,
            Runnable onClose,
            Runnable onEvict) {
        this.sessionId = sessionId;
        this.store = store;
        this.lock = lock;
        this.pendingHeader = pendingHeader;
        this.tree = new SessionTree(initial);
        this.interceptors = interceptors == null ? List.of() : interceptors;
        this.emit = SessionEvent.Listener.safe(emit);
        this.stateSupplier = stateSupplier;
        this.onClose = onClose;
        this.onEvict = onEvict;
    }

    <T> T read(Supplier<T> fn) {
        lock.lock();
        try {
            return fn.get();
        } finally {
            lock.unlock();
        }
    }

    boolean contains(String entryId) {
        return read(() -> tree.contains(entryId));
    }

    String leafId() {
        return read(tree::leafId);
    }

    List<SessionEntry> entries() {
        return read(tree::entries);
    }

    List<SessionEntry> branch(String fromLeafId) {
        return read(() -> tree.branch(fromLeafId));
    }

    Optional<String> sessionName() {
        return read(tree::sessionName);
    }

    Optional<String> label(String targetId) {
        return read(() -> tree.label(targetId));
    }

    Map<String, String> labelsFor(Set<String> targetIds) {
        return read(() -> tree.labelsFor(targetIds));
    }

    Usage totalUsage() {
        return read(tree::totalUsage);
    }

    Optional<SessionState.Snapshot> restoredStateSnapshot() {
        return read(tree::restoredStateSnapshot);
    }

    List<SessionManager.TreeNode> tree() {
        return read(tree::tree);
    }

    String newEntryId() {
        return read(tree::newEntryId);
    }

    @Override
    public List<Message> snapshot() {
        return read(tree::projectMessages);
    }

    @Override
    public void append(Message message) {
        appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, message));
    }

    @Override
    public Optional<List<Message>> compact(Compaction compaction) {
        Objects.requireNonNull(compaction, "compaction");
        return runCompact(Compaction.Request.manual(null), compaction, () -> compaction);
    }

    @Override
    public Optional<List<Message>> compact(Compaction.Request request, Supplier<Compaction> summarizer) {
        Objects.requireNonNull(summarizer, "summarizer");
        return runCompact(request == null ? Compaction.Request.manual(null) : request, null, summarizer);
    }

    private Optional<List<Message>> runCompact(
            Compaction.Request request, Compaction initialCompaction, Supplier<Compaction> summarizer) {
        var initial = new SessionInterceptor.CompactCall(sessionId, request, initialCompaction, branch(null));
        return Chain.execute(interceptors, SessionInterceptor::interceptCompact, initial, call -> {
            boolean fromInterceptor =
                    call.compaction() != null && !Objects.equals(call.compaction(), initialCompaction);
            try {
                Compaction effective = call.compaction() != null ? call.compaction() : summarizer.get();
                if (effective == null || effective.summary().isBlank()) return Optional.empty();
                SessionEntry.Compaction entry;
                List<Message> compactedSnapshot;
                lock.lock();
                try {
                    List<SessionTree.Projected> projected = tree.projectWithIds();
                    int idx = effective.keepFromIndex();
                    if (idx < 0 || idx > projected.size()) {
                        throw new IllegalArgumentException("keepFromIndex (" + idx
                                + ") out of bounds for projected messages (" + projected.size() + ")");
                    }
                    String firstKeptEntryId = tree.resolveFirstKeptId(projected, idx);
                    SessionState curState = stateSupplier != null ? stateSupplier.get() : null;
                    entry = new SessionEntry.Compaction(
                            tree.newEntryId(),
                            tree.leafId(),
                            Instant.now(),
                            effective.summary(),
                            firstKeptEntryId,
                            effective.tokensBefore(),
                            effective.usage(),
                            effective.details(),
                            curState != null ? curState.snapshot() : null,
                            fromInterceptor);
                    persistAtomicLocked(entry);
                    compactedSnapshot = tree.projectMessages();
                } finally {
                    lock.unlock();
                }
                emit.accept(new SessionEvent.Compacted(sessionId, entry, effective, fromInterceptor));
                return Optional.of(compactedSnapshot);
            } catch (RuntimeException | Error error) {
                emit.accept(new SessionEvent.CompactFailed(sessionId, error, fromInterceptor));
                throw error;
            }
        });
    }

    @Override
    public <T> T withLock(Supplier<T> action) {
        return read(action);
    }

    @Override
    public boolean reset() {
        return reset(null);
    }

    @Override
    public boolean reset(SessionState nextState) {
        boolean proceeded = Chain.execute(
                interceptors, SessionInterceptor::interceptReset, new SessionInterceptor.ResetCall(sessionId), call -> {
                    lock.lock();
                    try {
                        navigateLocked(null, "", null, null, false);
                        SessionState curState =
                                nextState != null ? nextState : (stateSupplier != null ? stateSupplier.get() : null);
                        if (curState != null) appendStateLocked(curState.snapshot());
                    } finally {
                        lock.unlock();
                    }
                    return true;
                });
        if (proceeded) emit.accept(new SessionEvent.Reset(sessionId));
        return proceeded;
    }

    @Override
    public void persistState(SessionState state) {
        Objects.requireNonNull(state, "state");
        lock.lock();
        try {
            appendStateLocked(state.snapshot());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void appendUsage(String source, String provider, String modelId, Usage usage) {
        Objects.requireNonNull(usage, "usage");
        appendEntry((id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage));
    }

    @Override
    public boolean supportsCheckpoint() {
        return store.supportsConditionalAppend();
    }

    @Override
    public SessionCheckpoint.View checkpointView() {
        lock.lock();
        try {
            return recoveryView(tree.branch(null), tree.leafId());
        } finally {
            lock.unlock();
        }
    }

    static SessionCheckpoint.View recoveryView(List<SessionEntry> branch, String leafId) {
        SessionEntry.Checkpoint latest = null;
        int latestIndex = -1;
        List<Message> rawMessages = new ArrayList<>();
        int lastConversationIndex = -1;
        for (int i = 0; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.Checkpoint checkpoint) {
                latest = checkpoint;
                latestIndex = i;
            }
            if (entry instanceof SessionEntry.Message message) {
                rawMessages.add(message.message());
                if (!(message.message() instanceof Message.System)) lastConversationIndex = i;
            }
        }
        SessionCheckpoint payload = latest == null ? null : latest.checkpoint();
        boolean sealed = payload != null
                && payload.phase() == SessionCheckpoint.Phase.COMPLETED
                && latestIndex > lastConversationIndex;
        int recoveredTurn;
        int recoveredHandoffs;
        Map<UsageKey, Usage> recoveredUsage = new LinkedHashMap<>();
        if (payload != null && payload.phase() != SessionCheckpoint.Phase.COMPLETED) {
            recoveredUsage.putAll(payload.runUsageByKey());
            recoveredTurn = payload.turn() + accumulateProgress(branch, latestIndex + 1, branch.size(), recoveredUsage);
            recoveredHandoffs = payload.handoffs();
        } else {
            int floor = latestIndex + 1;
            int latestUser = latestUserIndex(branch, floor, branch.size());
            int start = latestUser < 0 ? floor : latestUser + 1;
            recoveredTurn = accumulateProgress(branch, start, branch.size(), recoveredUsage);
            recoveredHandoffs = 0;
        }
        return new SessionCheckpoint.View(
                leafId,
                payload,
                SessionCheckpoint.View.tailKind(rawMessages),
                sealed,
                SessionCheckpoint.View.unpairedToolCalls(rawMessages),
                recoveredTurn,
                recoveredHandoffs,
                recoveredUsage);
    }

    private static int latestUserIndex(List<SessionEntry> branch, int from, int to) {
        for (int i = to - 1; i >= from; i--) {
            if (branch.get(i) instanceof SessionEntry.Message message && message.message() instanceof Message.User) {
                return i;
            }
        }
        return -1;
    }

    private static int accumulateProgress(List<SessionEntry> branch, int from, int to, Map<UsageKey, Usage> usage) {
        int turn = 0;
        for (int i = from; i < to; i++) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.Message message) {
                if (message.message() instanceof Message.Assistant assistant) {
                    turn++;
                    addUsage(usage, "model", assistant.provider(), assistant.model(), assistant.usage());
                }
            } else if (entry instanceof SessionEntry.Compaction compaction) {
                addUsage(
                        usage,
                        "compaction",
                        detailString(compaction, "provider"),
                        detailString(compaction, "modelId"),
                        compaction.usage());
            } else if (entry instanceof SessionEntry.UsageRecord record) {
                addUsage(usage, record.source(), record.provider(), record.modelId(), record.usage());
            }
        }
        return turn;
    }

    private static void addUsage(
            Map<UsageKey, Usage> usage, String source, String provider, String modelId, Usage value) {
        if (value == null || value.totalTokens() <= 0) return;
        usage.merge(new UsageKey(source, provider, modelId), value, Usage::plus);
    }

    private static String detailString(SessionEntry.Compaction compaction, String key) {
        if (compaction.details() == null) return "";
        Object value = compaction.details().get(key);
        return value instanceof String string ? string : "";
    }

    @Override
    public Optional<String> appendCheckpoint(
            String expectedLeafId, SessionCheckpoint checkpoint, List<Message.ToolResult> toolResults) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        lock.lock();
        try {
            if (!store.supportsConditionalAppend()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "SessionStore does not support conditional append");
            }
            flushPendingHeaderLocked();
            List<SessionEntry> entries = new ArrayList<>();
            String parent = expectedLeafId;
            if (toolResults != null) {
                for (Message.ToolResult result : toolResults) {
                    SessionEntry.Message resultEntry =
                            new SessionEntry.Message(tree.newEntryId(), parent, Instant.now(), result);
                    entries.add(resultEntry);
                    parent = resultEntry.id();
                }
            }
            SessionEntry.Checkpoint checkpointEntry =
                    new SessionEntry.Checkpoint(tree.newEntryId(), parent, Instant.now(), checkpoint);
            entries.add(checkpointEntry);
            boolean appended;
            try {
                appended = store.appendIfLeaf(sessionId, expectedLeafId, entries);
            } catch (UnsupportedOperationException e) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "SessionStore does not support conditional append", e);
            }
            if (!appended) return Optional.empty();
            entries.forEach(tree::put);
            return Optional.of(checkpointEntry.id());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void onClose() {
        if (onClose != null) onClose.run();
    }

    @Override
    public void onEvict() {
        if (onEvict != null) onEvict.run();
    }

    String appendEntry(EntryFactory factory) {
        lock.lock();
        try {
            return appendEntryLocked(factory);
        } finally {
            lock.unlock();
        }
    }

    String[] navigate(
            String targetEntryId, String summary, Usage usage, Map<String, Object> details, boolean fromInterceptor) {
        lock.lock();
        try {
            return navigateLocked(targetEntryId, summary, usage, details, fromInterceptor);
        } finally {
            lock.unlock();
        }
    }

    private String appendStateLocked(SessionState.Snapshot snapshot) {
        return appendEntryLocked((id, parent, ts) -> new SessionEntry.State(id, parent, ts, snapshot));
    }

    private String appendEntryLocked(EntryFactory factory) {
        String id = tree.newEntryId();
        SessionEntry entry = factory.create(id, tree.leafId(), Instant.now());
        persistAtomicLocked(entry);
        return id;
    }

    private String[] navigateLocked(
            String targetEntryId, String summary, Usage usage, Map<String, Object> details, boolean fromInterceptor) {
        if (targetEntryId != null && !tree.contains(targetEntryId)) {
            throw new IllegalArgumentException("Entry not found: " + targetEntryId);
        }
        String oldLeaf = tree.leafId();
        var entry = new SessionEntry.BranchSummary(
                tree.newEntryId(),
                targetEntryId,
                Instant.now(),
                oldLeaf,
                summary == null ? "" : summary,
                usage,
                details,
                fromInterceptor);
        persistAtomicLocked(entry);
        return new String[] {oldLeaf, entry.id()};
    }

    private void flushPendingHeaderLocked() {
        if (pendingHeader != null) {
            store.writeHeader(sessionId, pendingHeader);
            pendingHeader = null;
        }
    }

    private void persistAtomicLocked(SessionEntry entry) {
        flushPendingHeaderLocked();
        store.append(sessionId, entry);
        tree.put(entry);
    }
}
