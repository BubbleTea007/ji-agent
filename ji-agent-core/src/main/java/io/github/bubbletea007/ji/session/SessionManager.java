package io.github.bubbletea007.ji.session;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.RunRecovery;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Manages linear append-only {@link SessionEntry} journals backed by a {@link SessionStore} under
 * per-session striped {@link ReentrantLock}s, supporting prefix {@link #fork}, non-destructive
 * compaction, O(1) header metadata/titles, idle/capacity eviction, and {@link SessionEvent}s.
 */
public final class SessionManager implements AutoCloseable {
    private static final int LOCK_STRIPES = 64;

    private record ActiveSession(
            AgentSession session,
            SessionLog log,
            CopyOnWriteArrayList<AgentSession.Subscription> subscriptions,
            AtomicReference<Instant> lastActivityAt,
            AtomicBoolean evicting) {
        void touch() {
            lastActivityAt.set(Instant.now());
        }

        void closeAll() {
            List<AgentSession.Subscription> toClose = List.copyOf(subscriptions);
            subscriptions.clear();
            for (AgentSession.Subscription sub : toClose) sub.close();
            session.close();
        }
    }

    private final Agent agent;
    private final SessionStore store;
    private final SessionEvent.Listener eventListener;
    private final ModelRegistry modelRegistry;
    private final Map<String, Agent> handoffAgents;
    private final String cwd;
    private final int maxActiveSessions;
    private final ConcurrentHashMap<String, ActiveSession> active = new ConcurrentHashMap<>();
    private final Set<String> deleting = ConcurrentHashMap.newKeySet();
    private final ReentrantLock[] lockStripes = createStripes();
    private final AtomicBoolean closed = new AtomicBoolean();

    private static ReentrantLock[] createStripes() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) locks[i] = new ReentrantLock();
        return locks;
    }

    private SessionManager(
            Agent agent,
            SessionStore store,
            List<SessionEvent.Listener> eventListeners,
            Consumer<Throwable> errorHandler,
            ModelRegistry modelRegistry,
            Map<String, Agent> handoffAgents,
            String cwd,
            int maxActiveSessions) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.store = Objects.requireNonNull(store, "store");
        Consumer<Throwable> effectiveOnError = errorHandler != null ? errorHandler : agent.errorHandler();
        SessionEvent.Listener combined = SessionEvent.Listener.NONE;
        if (eventListeners != null) {
            for (SessionEvent.Listener listener : eventListeners) {
                combined = combined.andThen(SessionEvent.Listener.safe(listener, effectiveOnError));
            }
        }
        this.eventListener = combined;
        this.modelRegistry = modelRegistry;
        this.handoffAgents = handoffAgents == null || handoffAgents.isEmpty() ? Map.of() : Map.copyOf(handoffAgents);
        this.cwd = (cwd == null || cwd.isBlank()) ? System.getProperty("user.dir") : cwd;
        this.maxActiveSessions = Math.max(0, maxActiveSessions);
    }

    public static SessionManager of(Agent agent, SessionStore store) {
        return new SessionManager(agent, store, List.of(), agent.errorHandler(), null, Map.of(), null, 0);
    }

    public static Builder builder(Agent agent, SessionStore store) {
        return new Builder(agent, store);
    }

    public SessionStore store() {
        return store;
    }

    /** Returns the configured {@link ModelRegistry}, or {@code null} if none was attached. */
    public ModelRegistry modelRegistry() {
        return modelRegistry;
    }

    public Optional<SessionHeader> header(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        if (hit != null) {
            Optional<SessionHeader> cached = hit.log().cachedHeader();
            if (cached.isPresent()) return cached;
        }
        return store.loadHeader(sessionId);
    }

    /** O(1) session title lookup from {@link SessionHeader#title()} without scanning transcript entries. */
    public Optional<String> sessionName(String sessionId) {
        return header(sessionId).map(SessionHeader::title).filter(title -> title != null && !title.isBlank());
    }

    public AgentSession open() {
        return open(UUID.randomUUID().toString(), null);
    }

    public AgentSession open(String sessionId) {
        return open(sessionId, null);
    }

    public AgentSession open(String sessionId, String cwd) {
        ensureOpen();
        String id =
                (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId;
        String effectiveCwd = (cwd == null || cwd.isBlank()) ? this.cwd : cwd;
        ReentrantLock lock = lockFor(id);
        Activated activated;
        lock.lock();
        try {
            ensureOpen();
            ensureNotDeleting(id);
            ActiveSession existing = active.get(id);
            if (existing != null) {
                existing.touch();
                return existing.session();
            }
            SessionStore.SessionData data = store.loadSession(id);
            List<SessionEntry> loaded = data.entries();
            SessionHeader existingHeader = data.header().orElse(null);
            SessionHeader pendingHeader = data.exists() ? null : SessionHeader.create(id, effectiveCwd, null);
            SessionEvent.StartReason reason =
                    data.exists() ? SessionEvent.StartReason.RESUME : SessionEvent.StartReason.NEW;
            activated = activate(id, existingHeader, pendingHeader, loaded, reason);
        } finally {
            lock.unlock();
        }
        emitActivated(activated);
        enforceCapacity(id);
        return activated.session();
    }

    /** Opens an existing session without creating a new one; returns empty when absent. */
    public Optional<AgentSession> openExisting(String sessionId) {
        ensureOpen();
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        ReentrantLock lock = lockFor(sessionId);
        Activated activated;
        lock.lock();
        try {
            ensureOpen();
            if (deleting.contains(sessionId)) return Optional.empty();
            ActiveSession existing = active.get(sessionId);
            if (existing != null) {
                existing.touch();
                return Optional.of(existing.session());
            }
            SessionStore.SessionData data = store.loadSession(sessionId);
            if (!data.exists()) return Optional.empty();
            activated = activate(
                    sessionId, data.header().orElse(null), null, data.entries(), SessionEvent.StartReason.RESUME);
        } finally {
            lock.unlock();
        }
        emitActivated(activated);
        enforceCapacity(sessionId);
        return Optional.of(activated.session());
    }

    /**
     * Forks a new linear session by copying the prefix up to {@code fromEntryId} (or the full tape
     * if {@code fromEntryId} is {@code null}) under the source session's exclusive lifecycle gate.
     */
    public AgentSession fork(AgentSession source, String fromEntryId, String newSessionId) {
        ensureOpen();
        Objects.requireNonNull(source, "source");
        String targetId = (newSessionId == null || newSessionId.isBlank())
                ? UUID.randomUUID().toString()
                : newSessionId;
        String srcId = source.id();
        ActiveSession live = active.get(srcId);
        if (live != null && live.session() != source) {
            throw new IllegalStateException("Source session handle does not match active session: " + srcId);
        }
        Supplier<AgentSession> doFork = () -> {
            int firstIdx = Math.min(stripeIndex(targetId), stripeIndex(srcId));
            int secondIdx = Math.max(stripeIndex(targetId), stripeIndex(srcId));
            ReentrantLock firstLock = lockStripes[firstIdx];
            ReentrantLock secondLock = firstIdx == secondIdx ? null : lockStripes[secondIdx];
            Activated activated;
            firstLock.lock();
            if (secondLock != null) secondLock.lock();
            try {
                ensureOpen();
                ensureNotDeleting(srcId);
                ensureNotDeleting(targetId);
                ActiveSession current = active.get(srcId);
                if (current != null && current.session() != source) {
                    throw new IllegalStateException("Source session handle does not match active session: " + srcId);
                }
                if (live == null && current != null && current.session().isRunning()) {
                    throw new IllegalStateException("Cannot fork while source session is running: " + srcId);
                }
                if (active.containsKey(targetId) || store.loadSession(targetId).exists()) {
                    throw new IllegalArgumentException("Target session already exists: " + targetId);
                }
                SessionLog srcLog = resolveLog(srcId);
                List<SessionEntry> prefix = srcLog.prefix(fromEntryId);
                if (fromEntryId != null && prefix.isEmpty()) {
                    throw new IllegalArgumentException("Entry not found: " + fromEntryId);
                }
                String parentEntryId =
                        prefix.isEmpty() ? null : prefix.getLast().id();
                if (!prefix.isEmpty() && !RunRecovery.isForkSafe(SessionLog.recoveryView(prefix, parentEntryId))) {
                    throw new JiException(JiException.Code.SESSION, "Cannot fork at unstable boundary: " + fromEntryId);
                }
                String sourceCwd = header(srcId)
                        .map(SessionHeader::cwd)
                        .filter(c -> c != null && !c.isBlank())
                        .orElse(cwd);
                SessionHeader forkHeader = SessionHeader.create(targetId, sourceCwd, srcId, parentEntryId);
                // Validate handoff target resolution before writing anything to the store.
                resolveTarget(prefix, SessionState.fromAgent(agent));
                store.writeHeader(targetId, forkHeader);
                try {
                    if (!prefix.isEmpty()) store.appendAll(targetId, prefix);
                } catch (RuntimeException e) {
                    store.delete(targetId);
                    throw e;
                }
                activated = activate(targetId, forkHeader, null, prefix, SessionEvent.StartReason.FORK);
            } finally {
                if (secondLock != null) secondLock.unlock();
                firstLock.unlock();
            }
            emitActivated(activated);
            eventListener.accept(new SessionEvent.Forked(source, activated.session(), fromEntryId));
            enforceCapacity(targetId);
            return activated.session();
        };
        return live != null ? live.session().withExclusiveAccess(doFork) : doFork.get();
    }

    public Optional<List<Message>> compact(AgentSession session, Compaction compaction) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(compaction, "compaction");
        return session.withExclusiveAccess(() -> {
            ActiveSession hit = active.get(session.id());
            if (hit == null || hit.session() != session) {
                throw new IllegalStateException("Session is not active in this SessionManager: " + session.id());
            }
            hit.touch();
            return hit.log().compact(compaction);
        });
    }

    /** Appends external usage while the session is idle. */
    public String appendUsage(String sessionId, String source, String provider, String modelId, Usage usage) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(usage, "usage");
        ensureOpen();
        ActiveSession live = active.get(sessionId);
        if (live != null) {
            return live.session()
                    .withExclusiveAccess(() -> withLog(sessionId, log -> {
                        if (active.get(sessionId) != live) {
                            throw new IllegalStateException("Session is no longer active: " + sessionId);
                        }
                        return log.appendEntry((id, parent, ts) ->
                                new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage));
                    }));
        }
        return withLog(sessionId, log -> {
            ensureNotDeleting(sessionId);
            ActiveSession hit = active.get(sessionId);
            if (hit != null && hit.session().isRunning()) {
                throw new IllegalStateException("Cannot append external usage while session is running");
            }
            SessionStore.SessionData data = store.loadSession(sessionId);
            if (hit == null && !data.exists()) {
                throw new IllegalArgumentException("Session not found: " + sessionId);
            }
            return log.appendEntry(
                    (id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage));
        });
    }

    public Usage totalUsage(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        return hit != null ? hit.log().totalUsage() : SessionLog.totalUsage(store.load(sessionId));
    }

    /** Updates the session's title directly in {@link SessionHeader} (O(1) for both active and inactive sessions). */
    public void rename(AgentSession session, String name) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        String cleaned = name == null ? null : name.replaceAll("[\\r\\n]+", " ").trim();
        String finalName = (cleaned != null && cleaned.isEmpty()) ? null : cleaned;
        String id = session.id();
        ReentrantLock lock = lockFor(id);
        lock.lock();
        try {
            ensureOpen();
            ensureNotDeleting(id);
            ActiveSession hit = active.get(id);
            if (hit != null) {
                hit.log().updateTitle(finalName);
                hit.touch();
            } else {
                SessionHeader base = store.loadHeader(id)
                        .orElseThrow(() -> new IllegalArgumentException("Session not found: " + id));
                store.updateHeader(id, base.withTitle(finalName));
            }
        } finally {
            lock.unlock();
        }
        eventListener.accept(new SessionEvent.Renamed(session, finalName));
    }

    public List<SessionEntry> entries(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        return hit != null ? hit.log().entries() : store.load(sessionId);
    }

    public String leafId(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        if (hit != null) return hit.log().leafId();
        List<SessionEntry> loaded = store.load(sessionId);
        return loaded.isEmpty() ? null : loaded.getLast().id();
    }

    public List<Message> projectContext(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        return hit != null ? hit.log().snapshot() : SessionLog.projectMessages(store.load(sessionId));
    }

    public Set<String> listIds() {
        return store.listIds();
    }

    public Optional<Instant> lastUpdatedAt(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ActiveSession hit = active.get(sessionId);
        if (hit != null) {
            List<SessionEntry> list = hit.log().entries();
            if (!list.isEmpty()) return Optional.ofNullable(list.getLast().timestamp());
        }
        return store.lastUpdatedAt(sessionId);
    }

    public void delete(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ReentrantLock lock = lockFor(sessionId);
        ActiveSession existing;
        lock.lock();
        try {
            if (!deleting.add(sessionId)) {
                throw new IllegalStateException("Session is already being deleted: " + sessionId);
            }
            existing = active.remove(sessionId);
        } finally {
            lock.unlock();
        }
        try {
            if (existing != null) {
                existing.closeAll();
                eventListener.accept(new SessionEvent.Closed(existing.session()));
            }
            lock.lock();
            try {
                store.delete(sessionId);
            } finally {
                lock.unlock();
            }
        } finally {
            lock.lock();
            try {
                deleting.remove(sessionId);
            } finally {
                lock.unlock();
            }
        }
    }

    public boolean evictIfIdle(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ensureOpen();
        ReentrantLock lock = lockFor(sessionId);
        ActiveSession evicted = null;
        lock.lock();
        try {
            ActiveSession hit = active.get(sessionId);
            if (hit != null && tryEvictLocked(hit)) evicted = hit;
        } finally {
            lock.unlock();
        }
        if (evicted == null) return false;
        eventListener.accept(new SessionEvent.Evicted(evicted.session()));
        return true;
    }

    public int evictIdleOlderThan(Duration maxIdle) {
        Objects.requireNonNull(maxIdle, "maxIdle");
        ensureOpen();
        Instant cutoff = Instant.now().minus(maxIdle);
        int evicted = 0;
        for (String id : List.copyOf(active.keySet())) {
            ReentrantLock lock = lockFor(id);
            ActiveSession evictedSession = null;
            lock.lock();
            try {
                ActiveSession hit = active.get(id);
                if (hit == null || hit.session().isRunning()) continue;
                Instant last = hit.lastActivityAt().get();
                if (last == null || !last.isBefore(cutoff)) continue;
                if (tryEvictLocked(hit)) evictedSession = hit;
            } finally {
                lock.unlock();
            }
            if (evictedSession != null) {
                evicted++;
                eventListener.accept(new SessionEvent.Evicted(evictedSession.session()));
            }
        }
        return evicted;
    }

    private static boolean tryEvictLocked(ActiveSession hit) {
        try {
            hit.session().withExclusiveAccess(() -> {
                hit.evicting().set(true);
                hit.closeAll();
                return null;
            });
            return true;
        } catch (IllegalStateException busyOrClosed) {
            return false;
        }
    }

    private void enforceCapacity(String protectedSessionId) {
        int cap = maxActiveSessions;
        if (cap <= 0) return;
        Set<String> skipped = new HashSet<>();
        skipped.add(protectedSessionId);
        for (int guard = 0; active.size() > cap && guard < 128; guard++) {
            String oldestId = null;
            Instant oldest = null;
            for (var entry : active.entrySet()) {
                if (skipped.contains(entry.getKey())) continue;
                ActiveSession hit = entry.getValue();
                if (hit.session().isRunning()) continue;
                Instant last = hit.lastActivityAt().get();
                if (oldestId == null || (last != null && (oldest == null || last.isBefore(oldest)))) {
                    oldestId = entry.getKey();
                    oldest = last;
                }
            }
            if (oldestId == null) return;
            if (!evictIfIdle(oldestId)) {
                skipped.add(oldestId);
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        // Stripe barrier so any in-flight open() that passed ensureOpen() completes or sees closed=true.
        List<ActiveSession> toClose = new ArrayList<>();
        for (ReentrantLock stripe : lockStripes) {
            stripe.lock();
            stripe.unlock();
        }
        for (String id : List.copyOf(active.keySet())) {
            ActiveSession removed = active.remove(id);
            if (removed != null) toClose.add(removed);
        }
        for (ActiveSession entry : toClose) {
            entry.closeAll();
            eventListener.accept(new SessionEvent.Closed(entry.session()));
        }
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("SessionManager is closed");
    }

    private void ensureNotDeleting(String sessionId) {
        if (deleting.contains(sessionId)) {
            throw new IllegalStateException("Session is being deleted: " + sessionId);
        }
    }

    private record Activated(
            AgentSession session, SessionState defaultState, SessionState restored, SessionEvent.StartReason reason) {}

    private record ResolvedTarget(SessionState state, Agent agent) {}

    private Activated activate(
            String id,
            SessionHeader existingHeader,
            SessionHeader pendingHeader,
            List<SessionEntry> entries,
            SessionEvent.StartReason reason) {
        SessionState defaultState = SessionState.fromAgent(agent);
        AtomicReference<ActiveSession> holder = new AtomicReference<>();
        SessionLog log = newLog(id, existingHeader, pendingHeader, entries, holder);
        ResolvedTarget target = resolveTarget(log.entries(), defaultState);
        SessionState restored = target.state();
        Agent restoredAgent = target.agent();
        AgentSession session = agent.newSession(id, log, restored);
        if (restoredAgent != agent) session.restoreState(restored, restoredAgent);
        CopyOnWriteArrayList<AgentSession.Subscription> subs = new CopyOnWriteArrayList<>();
        subs.add(session.onStateChange((prev, next) ->
                eventListener.accept(new SessionEvent.StateChanged(id, prev, next, SessionEvent.StateSource.SET))));
        subs.add(session.subscribe(event -> {
            if (event instanceof AgentEvent.AgentStart
                    || event instanceof AgentEvent.AgentEnd
                    || event instanceof AgentEvent.AgentFailed) {
                ActiveSession hit = holder.get();
                if (hit != null) hit.touch();
            }
        }));
        ActiveSession entry =
                new ActiveSession(session, log, subs, new AtomicReference<>(Instant.now()), new AtomicBoolean());
        active.put(id, entry);
        holder.set(entry);
        return new Activated(session, defaultState, restored, reason);
    }

    private void emitActivated(Activated activated) {
        eventListener.accept(new SessionEvent.Started(activated.session(), activated.reason()));
        if (!activated.restored().equals(activated.defaultState())) {
            eventListener.accept(new SessionEvent.StateChanged(
                    activated.session().id(),
                    activated.defaultState(),
                    activated.restored(),
                    SessionEvent.StateSource.RESTORE));
        }
    }

    private int stripeIndex(String sessionId) {
        return (Objects.requireNonNull(sessionId, "sessionId").hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES;
    }

    private ReentrantLock lockFor(String sessionId) {
        return lockStripes[stripeIndex(sessionId)];
    }

    private <T> T withLog(String sessionId, Function<SessionLog, T> action) {
        ensureOpen();
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            return action.apply(resolveLog(sessionId));
        } finally {
            lock.unlock();
        }
    }

    private Agent resolveAgentStrict(String activeAgentKey, String source) {
        if (activeAgentKey == null || activeAgentKey.isBlank()) return agent;
        Agent resolved = handoffAgents.get(activeAgentKey);
        if (resolved != null) return resolved;
        throw new JiException(
                JiException.Code.INVALID_CONFIG,
                "Unknown " + source + " handoff target: " + activeAgentKey
                        + "; register it via SessionManager.Builder.handoffAgent(...)");
    }

    private ResolvedTarget resolveTarget(List<SessionEntry> entries, SessionState fallback) {
        Optional<SessionState.Snapshot> snapOpt = SessionLog.restoredStateSnapshot(entries);
        if (snapOpt.isEmpty()) {
            return new ResolvedTarget(fallback, resolveAgentStrict(fallback.activeAgent(), "restored"));
        }
        SessionState.Snapshot snap = snapOpt.get();
        Agent resolvedAgent = resolveAgentStrict(snap.activeAgent(), "persisted");
        SessionState agentDefaults = resolvedAgent != agent ? SessionState.fromAgent(resolvedAgent) : fallback;
        ChatModel model = agentDefaults.model();
        if (modelRegistry != null && snap.provider() != null && snap.modelId() != null) {
            model = modelRegistry.find(snap.provider(), snap.modelId()).orElse(model);
        }
        ThinkingLevel level = snap.thinkingLevel() != null ? snap.thinkingLevel() : agentDefaults.thinkingLevel();
        String prompt = snap.systemPrompt() != null ? snap.systemPrompt() : agentDefaults.systemPrompt();
        String activeAgent = resolvedAgent == agent ? null : snap.activeAgent();
        return new ResolvedTarget(
                new SessionState(model, level, prompt, snap.activeTools(), activeAgent), resolvedAgent);
    }

    private SessionLog newLog(
            String sessionId,
            SessionHeader existingHeader,
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            AtomicReference<ActiveSession> holder) {
        return new SessionLog(
                sessionId,
                store,
                lockFor(sessionId),
                existingHeader,
                pendingHeader,
                initial,
                eventListener,
                () -> {
                    ActiveSession hit = holder.get();
                    return hit != null ? hit.session().state() : SessionState.fromAgent(agent);
                },
                () -> {
                    ActiveSession hit = holder.get();
                    if (hit != null
                            && active.remove(sessionId, hit)
                            && !hit.evicting().get()) {
                        eventListener.accept(new SessionEvent.Closed(hit.session()));
                    }
                },
                () -> {
                    ActiveSession hit = holder.get();
                    if (hit != null) active.remove(sessionId, hit);
                });
    }

    private SessionLog resolveLog(String sessionId) {
        ActiveSession hit = active.get(sessionId);
        if (hit != null) return hit.log();
        SessionStore.SessionData data = store.loadSession(sessionId);
        SessionHeader existingHeader = data.header().orElse(null);
        SessionHeader pendingHeader = data.exists() ? null : SessionHeader.create(sessionId, cwd, null);
        return newLog(sessionId, existingHeader, pendingHeader, data.entries(), new AtomicReference<>());
    }

    public static final class Builder {
        private final Agent agent;
        private final SessionStore store;
        private final List<SessionEvent.Listener> eventListeners = new ArrayList<>();
        private final Map<String, Agent> handoffAgents = new LinkedHashMap<>();
        private Consumer<Throwable> errorHandler;
        private ModelRegistry modelRegistry;
        private String cwd;
        private int maxActiveSessions;

        private Builder(Agent agent, SessionStore store) {
            this.agent = Objects.requireNonNull(agent, "agent");
            this.store = Objects.requireNonNull(store, "store");
        }

        public Builder onEvent(SessionEvent.Listener listener) {
            this.eventListeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public Builder listeners(Collection<? extends SessionEvent.Listener> listeners) {
            if (listeners != null) listeners.forEach(this::onEvent);
            return this;
        }

        public Builder onError(Consumer<Throwable> handler) {
            Objects.requireNonNull(handler, "handler");
            Consumer<Throwable> previous = this.errorHandler;
            this.errorHandler = previous == null
                    ? handler
                    : err -> {
                        try {
                            previous.accept(err);
                        } catch (RuntimeException ignored) {
                        }
                        handler.accept(err);
                    };
            return this;
        }

        public Builder modelRegistry(ModelRegistry registry) {
            this.modelRegistry = registry;
            return this;
        }

        public Builder handoffAgent(String key, Agent specialist) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(specialist, "specialist");
            if (key.isBlank()) throw new IllegalArgumentException("Handoff agent key must not be blank");
            this.handoffAgents.put(key, specialist);
            return this;
        }

        public Builder handoffAgents(Map<String, Agent> specialists) {
            if (specialists != null) specialists.forEach(this::handoffAgent);
            return this;
        }

        public Builder cwd(String cwd) {
            this.cwd = cwd;
            return this;
        }

        public Builder maxActiveSessions(int cap) {
            if (cap < 0) throw new IllegalArgumentException("maxActiveSessions >= 0");
            this.maxActiveSessions = cap;
            return this;
        }

        public SessionManager build() {
            return new SessionManager(
                    agent, store, eventListeners, errorHandler, modelRegistry, handoffAgents, cwd, maxActiveSessions);
        }
    }
}
