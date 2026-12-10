package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Manages append-only {@link SessionEntry} trees backed by a {@link SessionStore} with a single
 * source of truth ({@link SessionLog}), atomic {@link SessionState} persistence via
 * {@link AgentSession.History#persistState}, {@link SessionHeader} metadata, around-interceptable
 * {@link SessionInterceptor} policies, and a read-only {@link SessionEvent} stream.
 */
public final class SessionManager implements AutoCloseable {
    private static final int LOCK_STRIPES = 64;

    public record TreeNode(SessionEntry entry, List<TreeNode> children, String label) {}

    private record ActiveSession(AgentSession session, SessionLog log) {}

    private final Agent agent;
    private final SessionStore store;
    private final List<SessionInterceptor> interceptors;
    private final SessionEvent.Listener eventListener;
    private final ModelRegistry modelRegistry;
    private final String cwd;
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
            ModelRegistry modelRegistry,
            String cwd) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.store = Objects.requireNonNull(store, "store");
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        SessionEvent.Listener combined = SessionEvent.Listener.NONE;
        if (eventListeners != null) {
            for (SessionEvent.Listener listener : eventListeners) combined = combined.andThen(listener);
        }
        this.eventListener = combined;
        this.modelRegistry = modelRegistry;
        this.cwd = (cwd == null || cwd.isBlank()) ? System.getProperty("user.dir") : cwd;
    }

    public static SessionManager of(Agent agent, SessionStore store) {
        return new SessionManager(agent, store, List.of(), List.of(), null, null);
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
        ensureOpen();
        String id =
                (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId;
        ReentrantLock lock = lockFor(id);
        lock.lock();
        try {
            ensureOpen();
            ActiveSession existing = active.get(id);
            if (existing != null) {
                if (onAgentEvent != null) existing.session().subscribe(onAgentEvent);
                return existing.session();
            }
            List<SessionEntry> loaded = store.load(id);
            boolean hasHeader = store.loadHeader(id).isPresent();
            SessionHeader pendingHeader = (loaded.isEmpty() && !hasHeader) ? SessionHeader.create(id, cwd, null) : null;
            SessionEvent.StartReason reason =
                    (!loaded.isEmpty() || hasHeader) ? SessionEvent.StartReason.RESUME : SessionEvent.StartReason.NEW;
            Activated activated = activate(id, pendingHeader, loaded, reason, onAgentEvent);
            lock.unlock();
            try {
                emitActivated(activated);
                return activated.session();
            } finally {
                // lock already released
            }
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    /** Creates a new persisted session containing the root-to-{@code fromEntryId} branch of {@code source}. */
    public AgentSession fork(AgentSession source, String fromEntryId, String newSessionId) {
        ensureOpen();
        Objects.requireNonNull(source, "source");
        if (source.isRunning()) {
            throw new IllegalStateException("Cannot fork while source session is running");
        }
        String targetId = (newSessionId == null || newSessionId.isBlank())
                ? UUID.randomUUID().toString()
                : newSessionId;
        var initial = new SessionInterceptor.ForkCall(source, fromEntryId, targetId);
        AgentSession forked = SessionLog.chain(interceptors, SessionInterceptor::interceptFork, call -> {
                    String tid = Objects.requireNonNull(call.targetSessionId(), "targetSessionId");
                    ReentrantLock lock = lockFor(tid);
                    lock.lock();
                    try {
                        ensureOpen();
                        if (active.containsKey(tid)
                                || !store.load(tid).isEmpty()
                                || store.loadHeader(tid).isPresent()) {
                            throw new IllegalArgumentException("Target session already exists: " + tid);
                        }
                        SessionLog srcLog = resolveLog(call.source().id());
                        List<SessionEntry> path = srcLog.branch(call.fromEntryId());
                        if (path.isEmpty()) {
                            throw new IllegalArgumentException("Entry not found: " + call.fromEntryId());
                        }
                        List<SessionEntry> toWrite = new ArrayList<>(path);
                        Set<String> pathIds = new HashSet<>();
                        Set<String> alreadyLabeled = new HashSet<>();
                        for (SessionEntry e : path) {
                            pathIds.add(e.id());
                            if (e instanceof SessionEntry.Label l) alreadyLabeled.add(l.targetId());
                        }
                        Map<String, String> resolvedLabels = srcLog.labelsFor(pathIds);
                        String tailId = path.getLast().id();
                        for (var entry : resolvedLabels.entrySet()) {
                            if (!alreadyLabeled.contains(entry.getKey())) {
                                String labelId = srcLog.newEntryId();
                                toWrite.add(new SessionEntry.Label(
                                        labelId, tailId, Instant.now(), entry.getKey(), entry.getValue()));
                                tailId = labelId;
                            }
                        }
                        store.writeHeader(
                                tid,
                                SessionHeader.create(tid, cwd, call.source().id()));
                        store.appendAll(tid, toWrite);

                        Activated activated = activate(tid, null, toWrite, SessionEvent.StartReason.FORK, null);
                        lock.unlock();
                        emitActivated(activated);
                        eventListener.accept(
                                new SessionEvent.Forked(call.source(), activated.session(), call.fromEntryId()));
                        return activated.session();
                    } finally {
                        if (lock.isHeldByCurrentThread()) lock.unlock();
                    }
                })
                .proceed(initial);
        if (forked == null) throw new IllegalStateException("Session fork cancelled");
        return forked;
    }

    public boolean navigate(AgentSession session, String targetEntryId) {
        return navigateWithSummary(session, targetEntryId, null, null);
    }

    public boolean navigateWithSummary(AgentSession session, String targetEntryId, String summary, Usage usage) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        if (session.isRunning()) {
            throw new IllegalStateException("Cannot navigate while session is running");
        }
        SessionLog log = resolveLog(session.id());
        var initial =
                new SessionInterceptor.NavigateCall(session, log.leafId(), targetEntryId, summary, usage, null, null);
        return SessionLog.chain(interceptors, SessionInterceptor::interceptNavigate, call -> {
                    boolean fromInterceptor = !Objects.equals(call.summary(), summary)
                            || !Objects.equals(call.usage(), usage)
                            || !call.details().isEmpty();
                    ReentrantLock lock = lockFor(session.id());
                    lock.lock();
                    String[] leaves;
                    SessionState previousState;
                    SessionState branchState;
                    try {
                        leaves = log.navigate(
                                call.targetEntryId(), call.summary(), call.usage(), call.details(), fromInterceptor);
                        if (call.label() != null) {
                            log.appendEntry((id, parent, ts) ->
                                    new SessionEntry.Label(id, parent, ts, leaves[1], call.label()));
                        }
                        previousState = session.state();
                        branchState = resolveState(log, SessionState.fromAgent(agent));
                        if (!branchState.equals(previousState)) session.restoreState(branchState);
                    } finally {
                        lock.unlock();
                    }
                    if (!branchState.equals(previousState)) {
                        eventListener.accept(new SessionEvent.StateChanged(
                                session.id(), previousState, branchState, SessionEvent.StateSource.RESTORE));
                    }
                    eventListener.accept(new SessionEvent.TreeNavigated(
                            session, leaves[0], leaves[1], call.summary(), fromInterceptor));
                    return true;
                })
                .proceed(initial);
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
        return withLock(sessionId, () -> {
            SessionLog log = resolveLog(sessionId);
            if (!log.contains(targetId)) throw new IllegalArgumentException("Entry not found: " + targetId);
            return log.appendEntry(
                    (id, parent, ts) -> new SessionEntry.ContextEdit(id, parent, ts, targetId, replacement));
        });
    }

    public String appendCustom(String sessionId, String customType, Map<String, Object> data) {
        return withLock(
                sessionId,
                () -> resolveLog(sessionId)
                        .appendEntry((id, parent, ts) -> new SessionEntry.Custom(id, parent, ts, customType, data)));
    }

    public String appendCustomMessage(
            String sessionId, String customType, List<Content> content, Map<String, Object> details) {
        return withLock(
                sessionId,
                () -> resolveLog(sessionId)
                        .appendEntry((id, parent, ts) ->
                                new SessionEntry.CustomMessage(id, parent, ts, customType, content, details)));
    }

    public String appendLabel(String sessionId, String targetId, String label) {
        Objects.requireNonNull(targetId, "targetId");
        return withLock(sessionId, () -> {
            SessionLog log = resolveLog(sessionId);
            if (!log.contains(targetId)) throw new IllegalArgumentException("Entry not found: " + targetId);
            return log.appendEntry((id, parent, ts) -> new SessionEntry.Label(id, parent, ts, targetId, label));
        });
    }

    /**
     * Records auxiliary model usage (e.g. from subagents, classifiers, or custom extensions) into
     * the session log so {@link #totalUsage(String)} accounts for it across reloads.
     */
    public String appendUsage(String sessionId, String source, String provider, String modelId, Usage usage) {
        Objects.requireNonNull(usage, "usage");
        return withLock(
                sessionId,
                () -> resolveLog(sessionId)
                        .appendEntry((id, parent, ts) ->
                                new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage)));
    }

    /** Returns the cumulative token usage across all messages, compactions, branch summaries, and usage entries. */
    public Usage totalUsage(String sessionId) {
        return resolveLog(sessionId).totalUsage();
    }

    public String rename(AgentSession session, String name) {
        ensureOpen();
        Objects.requireNonNull(session, "session");
        String cleaned = name == null ? null : name.replaceAll("[\\r\\n]+", " ").trim();
        if (cleaned != null && cleaned.isEmpty()) cleaned = null;
        String finalName = cleaned;
        String entryId = withLock(
                session.id(),
                () -> resolveLog(session.id())
                        .appendEntry((id, parent, ts) -> new SessionEntry.Info(id, parent, ts, finalName)));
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
        if (existing != null) existing.session().close();
        lock.lock();
        try {
            if (!active.containsKey(sessionId)) store.delete(sessionId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (ActiveSession entry : List.copyOf(active.values())) entry.session().close();
        active.clear();
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("SessionManager is closed");
    }

    private record Activated(
            AgentSession session, SessionState defaultState, SessionState restored, SessionEvent.StartReason reason) {}

    private Activated activate(
            String id,
            SessionHeader pendingHeader,
            List<SessionEntry> entries,
            SessionEvent.StartReason reason,
            Consumer<AgentEvent> onAgentEvent) {
        SessionState defaultState = SessionState.fromAgent(agent);
        SessionLog log = newLog(id, pendingHeader, entries);
        SessionState restored = resolveState(log, defaultState);
        AgentSession session = agent.newSession(id, log, restored);
        session.onStateChange((prev, next) ->
                eventListener.accept(new SessionEvent.StateChanged(id, prev, next, SessionEvent.StateSource.SET)));
        if (onAgentEvent != null) session.subscribe(onAgentEvent);
        active.put(id, new ActiveSession(session, log));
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

    private ReentrantLock lockFor(String sessionId) {
        return lockStripes[
                (Objects.requireNonNull(sessionId, "sessionId").hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
    }

    private <T> T withLock(String sessionId, java.util.function.Supplier<T> action) {
        ensureOpen();
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private SessionState resolveState(SessionLog log, SessionState fallback) {
        Optional<SessionState.Snapshot> snapOpt = log.restoredStateSnapshot();
        if (snapOpt.isEmpty()) return fallback;
        SessionState.Snapshot snap = snapOpt.get();
        ChatModel model = fallback.model();
        if (modelRegistry != null && snap.provider() != null && snap.modelId() != null) {
            model = modelRegistry.find(snap.provider(), snap.modelId()).orElse(model);
        }
        ThinkingLevel level = snap.thinkingLevel() != null ? snap.thinkingLevel() : fallback.thinkingLevel();
        String prompt = snap.systemPrompt() != null ? snap.systemPrompt() : fallback.systemPrompt();
        return new SessionState(model, level, prompt, snap.activeTools());
    }

    private SessionLog newLog(String sessionId, SessionHeader pendingHeader, List<SessionEntry> initial) {
        return new SessionLog(
                sessionId,
                store,
                pendingHeader,
                initial,
                interceptors,
                eventListener,
                () -> {
                    ActiveSession hit = active.get(sessionId);
                    return hit != null ? hit.session().state() : SessionState.fromAgent(agent);
                },
                () -> {
                    ActiveSession removed = active.remove(sessionId);
                    if (removed != null) eventListener.accept(new SessionEvent.Closed(removed.session()));
                });
    }

    private SessionLog resolveLog(String sessionId) {
        ActiveSession hit = active.get(sessionId);
        if (hit != null) return hit.log();
        List<SessionEntry> loaded = store.load(sessionId);
        SessionHeader pendingHeader =
                (loaded.isEmpty() && store.loadHeader(sessionId).isEmpty())
                        ? SessionHeader.create(sessionId, cwd, null)
                        : null;
        return newLog(sessionId, pendingHeader, loaded);
    }

    public static final class Builder {
        private final Agent agent;
        private final SessionStore store;
        private final List<SessionInterceptor> interceptors = new ArrayList<>();
        private final List<SessionEvent.Listener> eventListeners = new ArrayList<>();
        private ModelRegistry modelRegistry;
        private String cwd;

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

        public Builder modelRegistry(ModelRegistry registry) {
            this.modelRegistry = registry;
            return this;
        }

        public Builder cwd(String cwd) {
            this.cwd = cwd;
            return this;
        }

        public SessionManager build() {
            return new SessionManager(agent, store, interceptors, eventListeners, modelRegistry, cwd);
        }
    }
}
