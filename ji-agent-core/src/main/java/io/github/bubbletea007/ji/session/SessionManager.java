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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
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
 * Manages append-only {@link SessionEntry} trees backed by a {@link SessionStore} under a single
 * per-session {@link ReentrantLock} shared with {@link SessionLog}, supporting branching,
 * non-destructive compaction, {@link SessionInterceptor} policies, and {@link SessionEvent}s.
 */
public final class SessionManager implements AutoCloseable {
    private static final int LOCK_STRIPES = 64;

    public record TreeNode(SessionEntry entry, List<TreeNode> children, String label) {}

    private record ActiveSession(
            AgentSession session,
            SessionLog log,
            Set<Consumer<AgentEvent>> openListeners,
            List<AgentSession.Subscription> subscriptions,
            AtomicReference<Instant> lastActivityAt) {
        void touch() {
            lastActivityAt.set(Instant.now());
        }

        void addOpenListener(Consumer<AgentEvent> listener) {
            if (listener != null && openListeners.add(listener)) {
                subscriptions.add(session.subscribe(listener));
            }
        }

        void closeAll() {
            for (AgentSession.Subscription sub : subscriptions) sub.close();
            subscriptions.clear();
            openListeners.clear();
            session.close();
        }
    }

    private final Agent agent;
    private final SessionStore store;
    private final List<SessionInterceptor> interceptors;
    private final SessionEvent.Listener eventListener;
    private final ModelRegistry modelRegistry;
    private final Map<String, Agent> handoffAgents;
    private final String cwd;
    private final int maxActiveSessions;
    private final ConcurrentHashMap<String, ActiveSession> active = new ConcurrentHashMap<>();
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
            List<SessionInterceptor> interceptors,
            List<SessionEvent.Listener> eventListeners,
            Consumer<Throwable> errorHandler,
            ModelRegistry modelRegistry,
            Map<String, Agent> handoffAgents,
            String cwd,
            int maxActiveSessions) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.store = Objects.requireNonNull(store, "store");
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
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
        return new SessionManager(agent, store, List.of(), List.of(), agent.errorHandler(), null, Map.of(), null, 0);
    }

    public static Builder builder(Agent agent, SessionStore store) {
        return new Builder(agent, store);
    }

    public SessionStore store() {
        return store;
    }

    public Optional<SessionHeader> header(String sessionId) {
        return store.loadHeader(sessionId);
    }

    public Optional<String> sessionName(String sessionId) {
        return resolveLog(sessionId).sessionName();
    }

    public Optional<String> label(String sessionId, String entryId) {
        return resolveLog(sessionId).label(entryId);
    }

    public AgentSession open() {
        return open(UUID.randomUUID().toString(), null);
    }

    public AgentSession open(String sessionId) {
        return open(sessionId, null);
    }

    public AgentSession open(String sessionId, Consumer<AgentEvent> onAgentEvent) {
        return open(sessionId, null, onAgentEvent);
    }

    public AgentSession open(String sessionId, String cwd, Consumer<AgentEvent> onAgentEvent) {
        ensureOpen();
        String id =
                (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId;
        String effectiveCwd = (cwd == null || cwd.isBlank()) ? this.cwd : cwd;
        ReentrantLock lock = lockFor(id);
        Activated activated;
        lock.lock();
        try {
            ensureOpen();
            ActiveSession existing = active.get(id);
            if (existing != null) {
                existing.addOpenListener(onAgentEvent);
                existing.touch();
                return existing.session();
            }
            SessionStore.SessionData data = store.loadSession(id);
            List<SessionEntry> loaded = data.entries();
            SessionHeader pendingHeader = data.exists() ? null : SessionHeader.create(id, effectiveCwd, null);
            SessionEvent.StartReason reason =
                    data.exists() ? SessionEvent.StartReason.RESUME : SessionEvent.StartReason.NEW;
            activated = activate(id, pendingHeader, loaded, reason, onAgentEvent);
        } finally {
            lock.unlock();
        }
        emitActivated(activated);
        enforceCapacity(id);
        return activated.session();
    }

    /**
     * Opens an existing session without creating a new one. Returns empty when neither a header nor
     * any entries exist; storage and parse failures still propagate as exceptions.
     */
    public Optional<AgentSession> openExisting(String sessionId) {
        ensureOpen();
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        ReentrantLock lock = lockFor(sessionId);
        Activated activated = null;
        lock.lock();
        try {
            ensureOpen();
            ActiveSession existing = active.get(sessionId);
            if (existing != null) {
                existing.touch();
                return Optional.of(existing.session());
            }
            SessionStore.SessionData data = store.loadSession(sessionId);
            if (!data.exists()) return Optional.empty();
            activated = activate(sessionId, null, data.entries(), SessionEvent.StartReason.RESUME, null);
        } finally {
            lock.unlock();
        }
        emitActivated(activated);
        enforceCapacity(sessionId);
        return Optional.of(activated.session());
    }

    public AgentSession fork(AgentSession source, String fromEntryId, String newSessionId) {
        ensureOpen();
        Objects.requireNonNull(source, "source");
        if (source.isRunning()) throw new IllegalStateException("Cannot fork while source session is running");
        String targetId = (newSessionId == null || newSessionId.isBlank())
                ? UUID.randomUUID().toString()
                : newSessionId;
        var initial = new SessionInterceptor.ForkCall(source, fromEntryId, targetId);
        AgentSession forked = Chain.execute(interceptors, SessionInterceptor::interceptFork, initial, call -> {
            String tid = Objects.requireNonNull(call.targetSessionId(), "targetSessionId");
            String srcId = call.source().id();
            int firstIdx = Math.min(stripeIndex(tid), stripeIndex(srcId));
            int secondIdx = Math.max(stripeIndex(tid), stripeIndex(srcId));
            ReentrantLock firstLock = lockStripes[firstIdx];
            ReentrantLock secondLock = firstIdx == secondIdx ? null : lockStripes[secondIdx];
            Activated activated;
            firstLock.lock();
            if (secondLock != null) secondLock.lock();
            try {
                ensureOpen();
                if (active.containsKey(tid) || store.loadSession(tid).exists()) {
                    throw new IllegalArgumentException("Target session already exists: " + tid);
                }
                SessionLog srcLog = resolveLog(srcId);
                List<SessionEntry> path = srcLog.branch(call.fromEntryId());
                if (path.isEmpty()) {
                    throw new IllegalArgumentException("Entry not found: " + call.fromEntryId());
                }
                if (!RunRecovery.isForkSafe(
                        SessionLog.recoveryView(path, path.getLast().id()))) {
                    throw new JiException(
                            JiException.Code.SESSION, "Cannot fork at unstable boundary: " + call.fromEntryId());
                }
                resolveTarget(path, SessionState.fromAgent(agent));
                List<SessionEntry> toWrite = new ArrayList<>(path);
                Set<String> pathIds = new HashSet<>();
                Set<String> alreadyLabeled = new HashSet<>();
                for (SessionEntry e : path) {
                    pathIds.add(e.id());
                    if (e instanceof SessionEntry.Label l) alreadyLabeled.add(l.targetId());
                }
                String tailId = path.getLast().id();
                for (var entry : srcLog.labelsFor(pathIds).entrySet()) {
                    if (!alreadyLabeled.contains(entry.getKey())) {
                        String labelId = srcLog.newEntryId();
                        toWrite.add(new SessionEntry.Label(
                                labelId, tailId, Instant.now(), entry.getKey(), entry.getValue()));
                        tailId = labelId;
                    }
                }
                String sourceCwd = store.loadHeader(srcId)
                        .map(SessionHeader::cwd)
                        .filter(c -> c != null && !c.isBlank())
                        .orElse(cwd);
                store.writeHeader(tid, SessionHeader.create(tid, sourceCwd, srcId));
                store.appendAll(tid, toWrite);
                activated = activate(tid, null, toWrite, SessionEvent.StartReason.FORK, null);
            } finally {
                if (secondLock != null) secondLock.unlock();
                firstLock.unlock();
            }
            emitActivated(activated);
            eventListener.accept(new SessionEvent.Forked(call.source(), activated.session(), call.fromEntryId()));
            enforceCapacity(tid);
            return activated.session();
        });
        if (forked == null) throw new IllegalStateException("Session fork cancelled");
        return forked;
    }

    public boolean navigate(AgentSession session, String targetEntryId) {
        return navigateWithSummary(session, targetEntryId, null, null);
    }

    public boolean navigateWithSummary(AgentSession session, String targetEntryId, String summary, Usage usage) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        if (session.isRunning()) throw new IllegalStateException("Cannot navigate while session is running");
        SessionLog log = resolveLog(session.id());
        var initial =
                new SessionInterceptor.NavigateCall(session, log.leafId(), targetEntryId, summary, usage, null, null);
        return Chain.execute(interceptors, SessionInterceptor::interceptNavigate, initial, call -> {
            boolean fromInterceptor = !Objects.equals(call.summary(), summary)
                    || !Objects.equals(call.usage(), usage)
                    || !call.details().isEmpty();
            ReentrantLock lock = lockFor(session.id());
            String[] leaves;
            SessionState previousState;
            SessionState branchState;
            lock.lock();
            try {
                if (call.targetEntryId() != null && !log.contains(call.targetEntryId())) {
                    throw new IllegalArgumentException("Entry not found: " + call.targetEntryId());
                }
                List<SessionEntry> targetBranch =
                        call.targetEntryId() == null ? List.of() : log.branch(call.targetEntryId());
                ResolvedTarget target = resolveTarget(targetBranch, SessionState.fromAgent(agent));
                leaves = log.navigate(
                        call.targetEntryId(), call.summary(), call.usage(), call.details(), fromInterceptor);
                if (call.label() != null) {
                    log.appendEntry(
                            (id, parent, ts) -> new SessionEntry.Label(id, parent, ts, leaves[1], call.label()));
                }
                previousState = session.state();
                branchState = target.state();
                Agent targetAgent = target.agent();
                if (!branchState.equals(previousState) || targetAgent != session.agent()) {
                    session.restoreState(branchState, targetAgent);
                }
            } finally {
                lock.unlock();
            }
            if (!branchState.equals(previousState)) {
                eventListener.accept(new SessionEvent.StateChanged(
                        session.id(), previousState, branchState, SessionEvent.StateSource.RESTORE));
            }
            eventListener.accept(
                    new SessionEvent.TreeNavigated(session, leaves[0], leaves[1], call.summary(), fromInterceptor));
            return true;
        });
    }

    public Optional<List<Message>> compact(AgentSession session, Compaction compaction) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(compaction, "compaction");
        if (session.isRunning()) {
            throw new IllegalStateException("Cannot compact externally while session is running");
        }
        return resolveLog(session.id()).compact(compaction);
    }

    public String appendContextEdit(String sessionId, String targetId, List<Content> replacement) {
        Objects.requireNonNull(targetId, "targetId");
        return withLog(sessionId, log -> {
            if (!log.contains(targetId)) throw new IllegalArgumentException("Entry not found: " + targetId);
            return log.appendEntry(
                    (id, parent, ts) -> new SessionEntry.ContextEdit(id, parent, ts, targetId, replacement));
        });
    }

    public String appendCustom(String sessionId, String customType, Map<String, Object> data) {
        return withLog(
                sessionId,
                log -> log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(id, parent, ts, customType, data)));
    }

    public String appendCustomMessage(
            String sessionId, String customType, List<Content> content, Map<String, Object> details) {
        return withLog(
                sessionId,
                log -> log.appendEntry((id, parent, ts) ->
                        new SessionEntry.CustomMessage(id, parent, ts, customType, content, details)));
    }

    public String appendLabel(String sessionId, String targetId, String label) {
        Objects.requireNonNull(targetId, "targetId");
        return withLog(sessionId, log -> {
            if (!log.contains(targetId)) throw new IllegalArgumentException("Entry not found: " + targetId);
            return log.appendEntry((id, parent, ts) -> new SessionEntry.Label(id, parent, ts, targetId, label));
        });
    }

    /**
     * Appends external usage to the session tree. External usage is supported only while the
     * session is not running (including idle {@code SUSPENDED} / {@code CLAIMED} sessions, where it
     * joins the active logical-run interval). Usage produced while a run is active must be reported
     * through a {@code ToolResult} or a {@code UsageSink} so the run's budget and checkpoint see it.
     *
     * <p>This running-state check is a best-effort fence; conditional appends and the continuation
     * stream's leaf check remain the authoritative concurrency guards.
     *
     * @throws IllegalStateException when the active session is running
     */
    public String appendUsage(String sessionId, String source, String provider, String modelId, Usage usage) {
        Objects.requireNonNull(usage, "usage");
        return withLog(sessionId, log -> {
            ActiveSession hit = active.get(sessionId);
            if (hit != null && hit.session().isRunning()) {
                throw new IllegalStateException("Cannot append external usage while session is running");
            }
            return log.appendEntry(
                    (id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage));
        });
    }

    public Usage totalUsage(String sessionId) {
        return resolveLog(sessionId).totalUsage();
    }

    public String rename(AgentSession session, String name) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        String cleaned = name == null ? null : name.replaceAll("[\\r\\n]+", " ").trim();
        String finalName = (cleaned != null && cleaned.isEmpty()) ? null : cleaned;
        String entryId = withLog(
                session.id(),
                log -> log.appendEntry((id, parent, ts) -> new SessionEntry.Info(id, parent, ts, finalName)));
        eventListener.accept(new SessionEvent.Renamed(session, finalName));
        return entryId;
    }

    public List<SessionEntry> entries(String sessionId) {
        ActiveSession hit = active.get(sessionId);
        return hit != null ? hit.log().entries() : store.load(sessionId);
    }

    public String leafId(String sessionId) {
        ActiveSession hit = active.get(sessionId);
        if (hit != null) return hit.log().leafId();
        List<SessionEntry> loaded = store.load(sessionId);
        return loaded.isEmpty() ? null : loaded.getLast().id();
    }

    public List<SessionEntry> branch(String sessionId, String fromLeafId) {
        return resolveLog(sessionId).branch(fromLeafId);
    }

    public List<Message> projectContext(String sessionId) {
        return resolveLog(sessionId).snapshot();
    }

    public List<TreeNode> tree(String sessionId) {
        return resolveLog(sessionId).tree();
    }

    public Set<String> listIds() {
        return store.listIds();
    }

    /**
     * Returns the last-updated timestamp for {@code sessionId} without forcing a full entry scan
     * when the backing {@link SessionStore} supports O(1) metadata lookups.
     */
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
            existing = active.remove(sessionId);
        } finally {
            lock.unlock();
        }
        if (existing != null) existing.closeAll();
        lock.lock();
        try {
            if (!active.containsKey(sessionId)) store.delete(sessionId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Evicts an idle session from the active table and emits {@link SessionEvent.Evicted} after
     * releasing the per-session stripe lock. Running or already-closed sessions return
     * {@code false}; an in-flight run is never aborted. Direct calls to
     * {@link AgentSession#evictIfIdle()} do not emit {@link SessionEvent.Evicted}.
     */
    public boolean evictIfIdle(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        ensureOpen();
        ReentrantLock lock = lockFor(sessionId);
        ActiveSession evicted = null;
        lock.lock();
        try {
            ActiveSession hit = active.get(sessionId);
            if (hit != null && hit.session().evictIfIdle()) evicted = hit;
        } finally {
            lock.unlock();
        }
        if (evicted == null) return false;
        eventListener.accept(new SessionEvent.Evicted(evicted.session()));
        return true;
    }

    /**
     * Pull-based idle cleanup: evicts sessions whose last activity is older than {@code maxIdle}
     * and emits {@link SessionEvent.Evicted} outside each stripe lock. The host decides when to
     * call this; the core never starts a background thread.
     */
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
                if (hit.session().evictIfIdle()) evictedSession = hit;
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

    private void enforceCapacity(String protectedSessionId) {
        int cap = maxActiveSessions;
        if (cap <= 0) return;
        for (int guard = 0; active.size() > cap && guard < 128; guard++) {
            String oldestId = null;
            Instant oldest = null;
            for (var entry : active.entrySet()) {
                if (entry.getKey().equals(protectedSessionId)) continue;
                ActiveSession hit = entry.getValue();
                if (hit.session().isRunning()) continue;
                Instant last = hit.lastActivityAt().get();
                if (oldestId == null || (last != null && (oldest == null || last.isBefore(oldest)))) {
                    oldestId = entry.getKey();
                    oldest = last;
                }
            }
            if (oldestId == null) return;
            if (!evictIfIdle(oldestId)) return;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (ActiveSession entry : List.copyOf(active.values())) entry.closeAll();
        active.clear();
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("SessionManager is closed");
    }

    private record Activated(
            AgentSession session, SessionState defaultState, SessionState restored, SessionEvent.StartReason reason) {}

    private record ResolvedTarget(SessionState state, Agent agent) {}

    private Activated activate(
            String id,
            SessionHeader pendingHeader,
            List<SessionEntry> entries,
            SessionEvent.StartReason reason,
            Consumer<AgentEvent> onAgentEvent) {
        SessionState defaultState = SessionState.fromAgent(agent);
        AtomicReference<ActiveSession> holder = new AtomicReference<>();
        SessionLog log = newLog(id, pendingHeader, entries, holder);
        ResolvedTarget target = resolveTarget(log.branch(null), defaultState);
        SessionState restored = target.state();
        Agent restoredAgent = target.agent();
        AgentSession session = agent.newSession(id, log, restored);
        if (restoredAgent != agent) session.restoreState(restored, restoredAgent);
        List<AgentSession.Subscription> subs = new ArrayList<>(2);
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
                new ActiveSession(session, log, new HashSet<>(), subs, new AtomicReference<>(Instant.now()));
        entry.addOpenListener(onAgentEvent);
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

    private ResolvedTarget resolveTarget(List<SessionEntry> branch, SessionState fallback) {
        Optional<SessionState.Snapshot> snapOpt = SessionTree.restoredStateSnapshot(branch);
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
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            AtomicReference<ActiveSession> holder) {
        return new SessionLog(
                sessionId,
                store,
                lockFor(sessionId),
                pendingHeader,
                initial,
                interceptors,
                eventListener,
                () -> {
                    ActiveSession hit = holder.get();
                    return hit != null ? hit.session().state() : SessionState.fromAgent(agent);
                },
                () -> {
                    ActiveSession hit = holder.get();
                    if (hit != null && active.remove(sessionId, hit)) {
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
        SessionHeader pendingHeader = data.exists() ? null : SessionHeader.create(sessionId, cwd, null);
        return newLog(sessionId, pendingHeader, data.entries(), new AtomicReference<>());
    }

    public static final class Builder {
        private final Agent agent;
        private final SessionStore store;
        private final List<SessionInterceptor> interceptors = new ArrayList<>();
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

        public Builder interceptor(SessionInterceptor interceptor) {
            this.interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder interceptors(Collection<? extends SessionInterceptor> interceptors) {
            if (interceptors != null) interceptors.forEach(this::interceptor);
            return this;
        }

        public Builder onEvent(SessionEvent.Listener listener) {
            this.eventListeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public Builder listeners(Collection<? extends SessionEvent.Listener> listeners) {
            if (listeners != null) listeners.forEach(this::onEvent);
            return this;
        }

        /**
         * Registers a diagnostic handler for fault-isolated session event listeners. When no
         * explicit handler is configured, {@link Agent#errorHandler()} is used as the fallback;
         * explicit handlers replace that fallback and are composed in registration order.
         */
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

        /** Registers a specialist {@link Agent} by its handoff key for sticky restoration across reopen/navigate. */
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

        /**
         * Caps the number of active sessions. When a new session exceeds the cap, the oldest idle
         * sessions are evicted; running sessions are never killed and the newly opened or forked
         * session is protected from the first enforcement pass. {@code 0} (default) means no cap.
         *
         * <p>This is a soft in-process cap: concurrent opens are not serialized globally, so the
         * table may briefly exceed the cap until a later enforcement or eviction sweep.
         */
        public Builder maxActiveSessions(int cap) {
            if (cap < 0) throw new IllegalArgumentException("maxActiveSessions >= 0");
            this.maxActiveSessions = cap;
            return this;
        }

        public SessionManager build() {
            return new SessionManager(
                    agent,
                    store,
                    interceptors,
                    eventListeners,
                    errorHandler,
                    modelRegistry,
                    handoffAgents,
                    cwd,
                    maxActiveSessions);
        }
    }
}
