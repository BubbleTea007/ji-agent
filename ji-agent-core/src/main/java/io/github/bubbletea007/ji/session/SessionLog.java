package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.UsageKey;

/**
 * Package-private linear persistence and concurrency coordinator wrapping a {@link SessionTape}
 * under a per-session {@link ReentrantLock} shared with {@link SessionManager}.
 */
final class SessionLog implements AgentSession.History {
    @FunctionalInterface
    interface EntryFactory {
        SessionEntry create(String id, String parentId, Instant timestamp);
    }

    private final String sessionId;
    private final SessionStore store;
    private final ReentrantLock lock;
    private final SessionTape tape;
    private final SessionEvent.Listener emit;
    private final Supplier<SessionState> stateSupplier;
    private final Runnable onClose;
    private final Runnable onEvict;
    private SessionHeader pendingHeader;
    private SessionHeader activeHeader;

    SessionLog(
            String sessionId,
            SessionStore store,
            ReentrantLock lock,
            SessionHeader existingHeader,
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            SessionEvent.Listener emit,
            Supplier<SessionState> stateSupplier,
            Runnable onClose,
            Runnable onEvict) {
        this.sessionId = sessionId;
        this.store = store;
        this.lock = lock;
        this.activeHeader = existingHeader != null ? existingHeader : pendingHeader;
        this.pendingHeader = pendingHeader;
        this.tape = new SessionTape(initial);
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
        return read(() -> tape.contains(entryId));
    }

    String leafId() {
        return read(tape::leafId);
    }

    List<SessionEntry> entries() {
        return read(tape::entries);
    }

    List<SessionEntry> prefix(String upToEntryId) {
        return read(() -> tape.prefix(upToEntryId));
    }

    Usage totalUsage() {
        return read(tape::totalUsage);
    }

    Optional<SessionHeader> cachedHeader() {
        return read(() -> Optional.ofNullable(activeHeader));
    }

    void updateTitle(String title) {
        lock.lock();
        try {
            SessionHeader base = activeHeader != null
                    ? activeHeader
                    : store.loadHeader(sessionId).orElseGet(() -> SessionHeader.create(sessionId, null, null));
            SessionHeader updated = base.withTitle(title);
            if (pendingHeader != null) {
                pendingHeader = updated;
                store.writeHeader(sessionId, updated);
                pendingHeader = null;
            } else {
                store.updateHeader(sessionId, updated);
            }
            activeHeader = updated;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Message> snapshot() {
        return read(tape::projectMessages);
    }

    @Override
    public void append(Message message) {
        appendEntry((id, parent, ts) -> new SessionEntry.Message(id, parent, ts, message));
    }

    @Override
    public Optional<List<Message>> compact(Compaction compaction) {
        Objects.requireNonNull(compaction, "compaction");
        return compact(Compaction.Request.manual(null), () -> compaction);
    }

    @Override
    public Optional<List<Message>> compact(Compaction.Request request, Supplier<Compaction> summarizer) {
        Objects.requireNonNull(summarizer, "summarizer");
        try {
            Compaction effective = summarizer.get();
            if (effective == null || effective.summary().isBlank()) return Optional.empty();
            SessionEntry.Compaction entry;
            List<Message> compactedSnapshot;
            lock.lock();
            try {
                List<SessionTape.Projected> projected = tape.projectWithIds();
                int idx = effective.keepFromIndex();
                if (idx < 0 || idx > projected.size()) {
                    throw new IllegalArgumentException("keepFromIndex (" + idx
                            + ") out of bounds for projected messages (" + projected.size() + ")");
                }
                String firstKeptEntryId = tape.resolveFirstKeptId(projected, idx);
                SessionState curState = stateSupplier != null ? stateSupplier.get() : null;
                entry = new SessionEntry.Compaction(
                        tape.newEntryId(),
                        tape.leafId(),
                        Instant.now(),
                        effective.summary(),
                        firstKeptEntryId,
                        effective.tokensBefore(),
                        effective.usage(),
                        effective.details(),
                        curState != null ? curState.snapshot() : null);
                persistAtomicLocked(entry);
                compactedSnapshot = tape.projectMessages();
            } finally {
                lock.unlock();
            }
            emit.accept(new SessionEvent.Compacted(sessionId, entry, effective));
            return Optional.of(compactedSnapshot);
        } catch (RuntimeException | Error error) {
            emit.accept(new SessionEvent.CompactFailed(sessionId, error));
            throw error;
        }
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
        lock.lock();
        try {
            SessionHeader header = activeHeader != null
                    ? activeHeader
                    : store.loadHeader(sessionId).orElseGet(() -> SessionHeader.create(sessionId, null, null));
            store.delete(sessionId);
            tape.clear();
            activeHeader = header;
            pendingHeader = header;
            SessionState curState =
                    nextState != null ? nextState : (stateSupplier != null ? stateSupplier.get() : null);
            if (curState != null) appendStateLocked(curState.snapshot());
        } finally {
            lock.unlock();
        }
        emit.accept(new SessionEvent.Reset(sessionId));
        return true;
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
            return recoveryView(tape.entries(), tape.leafId());
        } finally {
            lock.unlock();
        }
    }

    static SessionCheckpoint.View recoveryView(List<SessionEntry> entries, String leafId) {
        SessionEntry.Checkpoint latest = null;
        int latestIndex = -1;
        List<Message> rawMessages = new ArrayList<>();
        int lastConversationIndex = -1;
        for (int i = 0; i < entries.size(); i++) {
            SessionEntry entry = entries.get(i);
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
            recoveredTurn =
                    payload.turn() + accumulateProgress(entries, latestIndex + 1, entries.size(), recoveredUsage);
            recoveredHandoffs = payload.handoffs();
        } else {
            int floor = latestIndex + 1;
            int latestUser = latestUserIndex(entries, floor, entries.size());
            int start = latestUser < 0 ? floor : latestUser + 1;
            recoveredTurn = accumulateProgress(entries, start, entries.size(), recoveredUsage);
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

    private static int latestUserIndex(List<SessionEntry> entries, int from, int to) {
        for (int i = to - 1; i >= from; i--) {
            if (entries.get(i) instanceof SessionEntry.Message message && message.message() instanceof Message.User) {
                return i;
            }
        }
        return -1;
    }

    private static int accumulateProgress(List<SessionEntry> entries, int from, int to, Map<UsageKey, Usage> usage) {
        int turn = 0;
        for (int i = from; i < to; i++) {
            SessionEntry entry = entries.get(i);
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
                            new SessionEntry.Message(tape.newEntryId(), parent, Instant.now(), result);
                    entries.add(resultEntry);
                    parent = resultEntry.id();
                }
            }
            SessionEntry.Checkpoint checkpointEntry =
                    new SessionEntry.Checkpoint(tape.newEntryId(), parent, Instant.now(), checkpoint);
            entries.add(checkpointEntry);
            boolean appended;
            try {
                appended = store.appendIfLeaf(sessionId, expectedLeafId, entries);
            } catch (UnsupportedOperationException e) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "SessionStore does not support conditional append", e);
            }
            if (!appended) return Optional.empty();
            entries.forEach(tape::put);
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

    private String appendStateLocked(SessionState.Snapshot snapshot) {
        return appendEntryLocked((id, parent, ts) -> new SessionEntry.State(id, parent, ts, snapshot));
    }

    private String appendEntryLocked(EntryFactory factory) {
        String id = tape.newEntryId();
        SessionEntry entry = factory.create(id, tape.leafId(), Instant.now());
        persistAtomicLocked(entry);
        return id;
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
        tape.put(entry);
    }
}
