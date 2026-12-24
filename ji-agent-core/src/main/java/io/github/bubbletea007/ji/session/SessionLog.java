package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
 * Package-private linear append-only journal and concurrency coordinator backing
 * {@link AgentSession.History} under a per-session striped {@link ReentrantLock} shared with
 * {@link SessionManager}.
 */
final class SessionLog implements AgentSession.History {
    @FunctionalInterface
    interface EntryFactory {
        SessionEntry create(String id, String parentId, Instant timestamp);
    }

    private record Projected(String entryId, Message message) {}

    private final String sessionId;
    private final SessionStore store;
    private final ReentrantLock lock;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, Integer> indexById = new HashMap<>();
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
        if (initial != null) {
            for (SessionEntry entry : initial) putLocked(entry);
        }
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

    String leafId() {
        return read(this::leafIdLocked);
    }

    List<SessionEntry> entries() {
        return read(() -> List.copyOf(entries));
    }

    List<SessionEntry> prefix(String upToEntryId) {
        return read(() -> {
            if (upToEntryId == null) return List.copyOf(entries);
            Integer idx = indexById.get(upToEntryId);
            return idx == null ? List.of() : List.copyOf(entries.subList(0, idx + 1));
        });
    }

    Usage totalUsage() {
        return read(() -> totalUsage(entries));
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
        return read(() -> projectMessages(entries));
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
                List<Projected> projected = projectWithIds(entries);
                int idx = effective.keepFromIndex();
                if (idx < 0 || idx > projected.size()) {
                    throw new IllegalArgumentException("keepFromIndex (" + idx
                            + ") out of bounds for projected messages (" + projected.size() + ")");
                }
                String firstKeptEntryId = resolveFirstKeptIdLocked(projected, idx);
                SessionState curState = stateSupplier != null ? stateSupplier.get() : null;
                entry = new SessionEntry.Compaction(
                        newEntryIdLocked(Set.of()),
                        leafIdLocked(),
                        Instant.now(),
                        effective.summary(),
                        firstKeptEntryId,
                        effective.tokensBefore(),
                        effective.usage(),
                        effective.details(),
                        curState != null ? curState.snapshot() : null);
                persistAtomicLocked(entry);
                compactedSnapshot = projectMessages(entries);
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
            entries.clear();
            indexById.clear();
            activeHeader = header;
            pendingHeader = header;
            SessionState curState =
                    nextState != null ? nextState : (stateSupplier != null ? stateSupplier.get() : null);
            if (curState != null) {
                appendStateLocked(curState.snapshot());
            } else {
                flushPendingHeaderLocked();
            }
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
            return recoveryView(entries, leafIdLocked());
        } finally {
            lock.unlock();
        }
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
            List<SessionEntry> batch = new ArrayList<>();
            Set<String> reservedIds = new HashSet<>();
            String parent = expectedLeafId;
            if (toolResults != null) {
                for (Message.ToolResult result : toolResults) {
                    String id = newEntryIdLocked(reservedIds);
                    reservedIds.add(id);
                    SessionEntry.Message resultEntry = new SessionEntry.Message(id, parent, Instant.now(), result);
                    batch.add(resultEntry);
                    parent = resultEntry.id();
                }
            }
            String cpId = newEntryIdLocked(reservedIds);
            SessionEntry.Checkpoint checkpointEntry =
                    new SessionEntry.Checkpoint(cpId, parent, Instant.now(), checkpoint);
            batch.add(checkpointEntry);
            // Persist before flushing pending header so a stale-leaf CAS failure writes nothing on a new session.
            boolean appended;
            try {
                appended = store.appendIfLeaf(sessionId, expectedLeafId, batch);
            } catch (UnsupportedOperationException e) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "SessionStore does not support conditional append", e);
            }
            if (!appended) return Optional.empty();
            flushPendingHeaderLocked();
            for (SessionEntry entry : batch) putLocked(entry);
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
        String id = newEntryIdLocked(Set.of());
        SessionEntry entry = factory.create(id, leafIdLocked(), Instant.now());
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
        putLocked(entry);
    }

    private void putLocked(SessionEntry entry) {
        Integer existing = indexById.get(entry.id());
        if (existing != null) {
            entries.set(existing, entry);
        } else {
            indexById.put(entry.id(), entries.size());
            entries.add(entry);
        }
    }

    private String leafIdLocked() {
        return entries.isEmpty() ? null : entries.getLast().id();
    }

    private String newEntryIdLocked(Set<String> reserved) {
        for (int i = 0; i < 64; i++) {
            String candidate = UUID.randomUUID().toString().substring(0, 8);
            if (!indexById.containsKey(candidate) && !reserved.contains(candidate)) return candidate;
        }
        return UUID.randomUUID().toString();
    }

    private String resolveFirstKeptIdLocked(List<Projected> projected, int keepFromIndex) {
        if (keepFromIndex >= projected.size()) return null;
        String candidateId = projected.get(keepFromIndex).entryId();
        Integer candidateIdx = indexById.get(candidateId);
        if (candidateIdx != null && entries.get(candidateIdx) instanceof SessionEntry.Compaction prev) {
            if (prev.firstKeptEntryId() != null) return prev.firstKeptEntryId();
            return keepFromIndex + 1 < projected.size()
                    ? projected.get(keepFromIndex + 1).entryId()
                    : null;
        }
        return candidateId;
    }

    static Usage totalUsage(List<SessionEntry> entries) {
        Usage total = Usage.ZERO;
        if (entries == null) return total;
        for (SessionEntry e : entries) {
            if (e instanceof SessionEntry.Message m && m.message() instanceof Message.Assistant a) {
                total = total.plus(a.usage());
            } else if (e instanceof SessionEntry.Compaction c && c.usage() != null) {
                total = total.plus(c.usage());
            } else if (e instanceof SessionEntry.UsageRecord u) {
                total = total.plus(u.usage());
            }
        }
        return total;
    }

    static Optional<SessionState.Snapshot> restoredStateSnapshot(List<SessionEntry> slice) {
        if (slice == null) return Optional.empty();
        for (int i = slice.size() - 1; i >= 0; i--) {
            SessionEntry e = slice.get(i);
            if (e instanceof SessionEntry.State s) return Optional.of(s.state());
            if (e instanceof SessionEntry.Compaction c && c.state() != null) return Optional.of(c.state());
        }
        return Optional.empty();
    }

    static List<Message> projectMessages(List<SessionEntry> entries) {
        if (entries == null || entries.isEmpty()) return List.of();
        return projectWithIds(entries).stream().map(Projected::message).toList();
    }

    private static List<Projected> projectWithIds(List<SessionEntry> entries) {
        int latestCompaction = -1;
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof SessionEntry.Compaction) {
                latestCompaction = i;
                break;
            }
        }
        List<Projected> out = new ArrayList<>();
        if (latestCompaction < 0) {
            for (SessionEntry e : entries) {
                if (e instanceof SessionEntry.Message m) out.add(new Projected(e.id(), m.message()));
            }
            return out;
        }
        SessionEntry.Compaction c = (SessionEntry.Compaction) entries.get(latestCompaction);
        if (!c.summary().isBlank()) {
            out.add(new Projected(c.id(), Compaction.summaryMessage(c.summary())));
        }
        boolean kept = false;
        String firstKept = c.firstKeptEntryId();
        for (int i = 0; i < latestCompaction; i++) {
            SessionEntry e = entries.get(i);
            if (!kept && firstKept != null && e.id().equals(firstKept)) kept = true;
            if (kept && e instanceof SessionEntry.Message m) {
                out.add(new Projected(e.id(), m.message()));
            }
        }
        for (int i = latestCompaction + 1; i < entries.size(); i++) {
            SessionEntry e = entries.get(i);
            if (e instanceof SessionEntry.Message m) {
                out.add(new Projected(e.id(), m.message()));
            }
        }
        return out;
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
}
