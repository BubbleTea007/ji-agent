package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Package-private single source of truth for a persisted session's append-only tree log.
 *
 * <p>Maintains entries in a single ordered {@link LinkedHashMap} and implements
 * {@link AgentSession.History} directly so {@link AgentSession#messages()} always reads the live
 * projection of the active branch. Never holds its intrinsic monitor across user hooks or event
 * listeners.
 */
final class SessionLog implements AgentSession.History {
    record Projected(String entryId, Message message) {}

    @FunctionalInterface
    interface EntryFactory {
        SessionEntry create(String id, String parentId, Instant timestamp);
    }

    @FunctionalInterface
    interface InterceptorInvoker<C, R> {
        R invoke(SessionInterceptor interceptor, C call, SessionInterceptor.Chain<C, R> next);
    }

    static <C, R> SessionInterceptor.Chain<C, R> chain(
            List<SessionInterceptor> interceptors,
            InterceptorInvoker<C, R> invoker,
            SessionInterceptor.Chain<C, R> terminal) {
        SessionInterceptor.Chain<C, R> cur = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            SessionInterceptor interceptor = interceptors.get(i);
            SessionInterceptor.Chain<C, R> next = cur;
            cur = call -> invoker.invoke(interceptor, call, next);
        }
        return cur;
    }

    private final String sessionId;
    private final SessionStore store;
    private final List<SessionInterceptor> interceptors;
    private final SessionEvent.Listener emit;
    private final Supplier<SessionState> stateSupplier;
    private final Runnable onClose;
    private final LinkedHashMap<String, SessionEntry> entries = new LinkedHashMap<>();
    private SessionHeader pendingHeader;
    private String leafId;

    SessionLog(
            String sessionId,
            SessionStore store,
            SessionHeader pendingHeader,
            List<SessionEntry> initial,
            List<SessionInterceptor> interceptors,
            SessionEvent.Listener emit,
            Supplier<SessionState> stateSupplier,
            Runnable onClose) {
        this.sessionId = sessionId;
        this.store = store;
        this.pendingHeader = pendingHeader;
        this.interceptors = interceptors == null ? List.of() : interceptors;
        this.emit = SessionEvent.Listener.safe(emit);
        this.stateSupplier = stateSupplier;
        this.onClose = onClose;
        for (SessionEntry e : initial) {
            entries.put(e.id(), e);
            leafId = e.id();
        }
    }

    synchronized boolean contains(String entryId) {
        return entryId != null && entries.containsKey(entryId);
    }

    synchronized String leafId() {
        return leafId;
    }

    synchronized List<SessionEntry> entries() {
        return List.copyOf(entries.values());
    }

    synchronized List<SessionEntry> branch(String fromLeafId) {
        if (entries.isEmpty()) return List.of();
        return pathToRoot(entries, fromLeafId != null ? fromLeafId : leafId);
    }

    synchronized Optional<String> sessionName() {
        List<SessionEntry> all = List.copyOf(entries.values());
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i) instanceof SessionEntry.Info info) {
                return Optional.ofNullable(info.name()).filter(s -> !s.isBlank());
            }
        }
        return Optional.empty();
    }

    synchronized Optional<String> label(String targetId) {
        return Optional.ofNullable(resolveLabels().get(targetId));
    }

    synchronized Map<String, String> labelsFor(Set<String> targetIds) {
        Map<String, String> all = resolveLabels();
        Map<String, String> filtered = new LinkedHashMap<>();
        all.forEach((k, v) -> {
            if (targetIds.contains(k)) filtered.put(k, v);
        });
        return filtered;
    }

    @Override
    public synchronized List<Message> snapshot() {
        return projectWithIds().stream().map(Projected::message).toList();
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
        List<SessionEntry> currentBranch = branch(null);
        var initial = new SessionInterceptor.CompactCall(sessionId, request, initialCompaction, currentBranch);
        return chain(interceptors, SessionInterceptor::interceptCompact, call -> {
                    boolean fromInterceptor =
                            call.compaction() != null && !Objects.equals(call.compaction(), initialCompaction);
                    try {
                        Compaction effective = call.compaction() != null ? call.compaction() : summarizer.get();
                        if (effective == null || effective.summary().isBlank()) return Optional.empty();
                        SessionEntry.Compaction entry;
                        List<Message> compactedSnapshot;
                        synchronized (this) {
                            List<Projected> projected = projectWithIds();
                            int idx = effective.keepFromIndex();
                            if (idx < 0 || idx > projected.size()) {
                                throw new IllegalArgumentException("keepFromIndex (" + idx
                                        + ") out of bounds for projected messages (" + projected.size() + ")");
                            }
                            String firstKeptEntryId = resolveFirstKeptId(projected, idx);
                            SessionState curState = stateSupplier != null ? stateSupplier.get() : null;
                            entry = new SessionEntry.Compaction(
                                    newEntryId(),
                                    leafId,
                                    Instant.now(),
                                    effective.summary(),
                                    firstKeptEntryId,
                                    effective.tokensBefore(),
                                    effective.usage(),
                                    effective.details(),
                                    curState != null ? curState.snapshot() : null,
                                    fromInterceptor);
                            persistAtomic(entry);
                            compactedSnapshot = snapshot();
                        }
                        emit.accept(new SessionEvent.Compacted(sessionId, entry, effective, fromInterceptor));
                        return Optional.of(compactedSnapshot);
                    } catch (RuntimeException | Error error) {
                        emit.accept(new SessionEvent.CompactFailed(sessionId, error, fromInterceptor));
                        throw error;
                    }
                })
                .proceed(initial);
    }

    private String resolveFirstKeptId(List<Projected> projected, int idx) {
        if (idx == projected.size()) return null;
        String candidateId = projected.get(idx).entryId();
        // If idx == 0 points at a prior Compaction summary, retain its original firstKeptEntryId
        if (idx == 0 && entries.get(candidateId) instanceof SessionEntry.Compaction prev) {
            return prev.firstKeptEntryId();
        }
        return candidateId;
    }

    @Override
    public boolean reset() {
        boolean proceeded = chain(interceptors, SessionInterceptor::interceptReset, call -> {
                    synchronized (this) {
                        navigate(null, "", null, null, false);
                        SessionState curState = stateSupplier != null ? stateSupplier.get() : null;
                        if (curState != null) appendState(curState.snapshot());
                    }
                    return true;
                })
                .proceed(new SessionInterceptor.ResetCall(sessionId));
        if (proceeded) emit.accept(new SessionEvent.Reset(sessionId));
        return proceeded;
    }

    @Override
    public void persistState(SessionState state) {
        appendState(Objects.requireNonNull(state, "state").snapshot());
    }

    @Override
    public void appendUsage(String source, String provider, String modelId, Usage usage) {
        Objects.requireNonNull(usage, "usage");
        appendEntry((id, parent, ts) -> new SessionEntry.UsageRecord(id, parent, ts, source, provider, modelId, usage));
    }

    /** Aggregates all recorded token usage across messages, compactions, branch summaries, and auxiliary usage entries. */
    synchronized Usage totalUsage() {
        Usage total = Usage.ZERO;
        for (SessionEntry e : entries.values()) {
            Usage u = switch (e) {
                case SessionEntry.Message m -> m.message() instanceof Message.Assistant a ? a.usage() : null;
                case SessionEntry.Compaction c -> c.usage();
                case SessionEntry.BranchSummary b -> b.usage();
                case SessionEntry.UsageRecord ur -> ur.usage();
                default -> null;
            };
            if (u != null) total = total.plus(u);
        }
        return total;
    }

    @Override
    public void onClose() {
        if (onClose != null) onClose.run();
    }

    synchronized String appendState(SessionState.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return appendEntry((id, parent, ts) -> new SessionEntry.State(id, parent, ts, snapshot));
    }

    /** Single-pass scan from current leaf to root for the latest persisted {@link SessionState.Snapshot}. */
    synchronized Optional<SessionState.Snapshot> restoredStateSnapshot() {
        if (entries.isEmpty() || leafId == null) return Optional.empty();
        List<SessionEntry> path = pathToRoot(entries, leafId);
        for (int i = path.size() - 1; i >= 0; i--) {
            SessionEntry e = path.get(i);
            if (e instanceof SessionEntry.State se) return Optional.of(se.state());
            if (e instanceof SessionEntry.Compaction ce && ce.state() != null) return Optional.of(ce.state());
        }
        return Optional.empty();
    }

    synchronized String appendEntry(EntryFactory factory) {
        String id = newEntryId();
        SessionEntry entry = factory.create(id, leafId, Instant.now());
        persistAtomic(entry);
        return id;
    }

    synchronized String[] navigate(
            String targetEntryId, String summary, Usage usage, Map<String, Object> details, boolean fromInterceptor) {
        if (targetEntryId != null && !entries.containsKey(targetEntryId)) {
            throw new IllegalArgumentException("Entry not found: " + targetEntryId);
        }
        String oldLeaf = leafId;
        var entry = new SessionEntry.BranchSummary(
                newEntryId(),
                targetEntryId,
                Instant.now(),
                oldLeaf,
                summary == null ? "" : summary,
                usage,
                details,
                fromInterceptor);
        persistAtomic(entry);
        return new String[] {oldLeaf, entry.id()};
    }

    /** Iterative post-order tree builder safe for arbitrarily deep linear sessions and cyclic parents. */
    synchronized List<SessionManager.TreeNode> tree() {
        Map<String, String> labels = resolveLabels();
        Map<String, List<SessionEntry>> childrenByParent = new HashMap<>();
        List<SessionEntry> roots = new ArrayList<>();
        for (SessionEntry e : entries.values()) {
            String pid = e.parentId();
            if (pid == null || pid.equals(e.id()) || !entries.containsKey(pid)) {
                roots.add(e);
            } else {
                childrenByParent.computeIfAbsent(pid, k -> new ArrayList<>()).add(e);
            }
        }
        Map<String, SessionManager.TreeNode> built = new HashMap<>();
        Deque<SessionEntry> stack = new ArrayDeque<>();
        Set<String> expanded = new HashSet<>();
        Set<String> inProgress = new HashSet<>();
        for (int i = roots.size() - 1; i >= 0; i--) stack.push(roots.get(i));
        while (!stack.isEmpty()) {
            SessionEntry cur = stack.peek();
            if (built.containsKey(cur.id())) {
                stack.pop();
                continue;
            }
            if (expanded.add(cur.id())) {
                inProgress.add(cur.id());
                List<SessionEntry> kids = childrenByParent.getOrDefault(cur.id(), List.of());
                for (int i = kids.size() - 1; i >= 0; i--) {
                    SessionEntry kid = kids.get(i);
                    if (!inProgress.contains(kid.id()) && !built.containsKey(kid.id())) stack.push(kid);
                }
            } else {
                stack.pop();
                inProgress.remove(cur.id());
                List<SessionEntry> kids = childrenByParent.getOrDefault(cur.id(), List.of());
                List<SessionManager.TreeNode> childNodes = new ArrayList<>(kids.size());
                for (SessionEntry kid : kids) {
                    SessionManager.TreeNode node = built.get(kid.id());
                    if (node != null) childNodes.add(node);
                }
                built.put(cur.id(), new SessionManager.TreeNode(cur, List.copyOf(childNodes), labels.get(cur.id())));
            }
        }
        List<SessionManager.TreeNode> result = new ArrayList<>(roots.size());
        for (SessionEntry r : roots) {
            SessionManager.TreeNode node = built.get(r.id());
            if (node != null) result.add(node);
        }
        return List.copyOf(result);
    }

    private Map<String, String> resolveLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        for (SessionEntry e : entries.values()) {
            if (e instanceof SessionEntry.Label l) {
                if (l.label() == null || l.label().isBlank()) labels.remove(l.targetId());
                else labels.put(l.targetId(), l.label());
            }
        }
        return labels;
    }

    private void persistAtomic(SessionEntry entry) {
        if (pendingHeader != null) {
            store.writeHeader(sessionId, pendingHeader);
            pendingHeader = null;
        }
        store.append(sessionId, entry);
        entries.put(entry.id(), entry);
        leafId = entry.id();
    }

    private List<Projected> projectWithIds() {
        if (entries.isEmpty() || leafId == null) return List.of();
        List<SessionEntry> path = pathToRoot(entries, leafId);
        int latestCompactionIdx = -1;
        SessionEntry.Compaction latestCompaction = null;
        for (int i = 0; i < path.size(); i++) {
            if (path.get(i) instanceof SessionEntry.Compaction c) {
                latestCompaction = c;
                latestCompactionIdx = i;
            }
        }

        List<SessionEntry> active = new ArrayList<>();
        if (latestCompaction == null) {
            active.addAll(path);
        } else {
            active.add(latestCompaction);
            boolean kept = false;
            for (int i = 0; i < latestCompactionIdx; i++) {
                SessionEntry e = path.get(i);
                if (e.id().equals(latestCompaction.firstKeptEntryId())) kept = true;
                if (kept && !(e instanceof SessionEntry.Message m && m.message() instanceof Message.System)) {
                    active.add(e);
                }
            }
            for (int i = latestCompactionIdx + 1; i < path.size(); i++) active.add(path.get(i));
        }

        Map<String, SessionEntry.ContextEdit> edits = new HashMap<>();
        for (SessionEntry e : active) {
            if (e instanceof SessionEntry.ContextEdit ce) edits.put(ce.targetId(), ce);
        }

        List<Projected> out = new ArrayList<>();
        for (int i = 0; i < active.size(); i++) {
            SessionEntry e = active.get(i);
            if (e instanceof SessionEntry.Compaction && i > 0) continue;
            SessionEntry.ContextEdit edit = edits.get(e.id());
            if (edit != null && edit.replacement() == null) continue;
            Message projected = projectOne(e, edit);
            if (projected != null) out.add(new Projected(e.id(), projected));
        }
        return List.copyOf(out);
    }

    private static Message projectOne(SessionEntry entry, SessionEntry.ContextEdit edit) {
        Message base = switch (entry) {
            case SessionEntry.Message m -> m.message();
            case SessionEntry.Compaction c -> Message.user("[Conversation summary]\n" + c.summary());
            case SessionEntry.BranchSummary b ->
                b.summary().isBlank() ? null : Message.user("[Branch summary]\n" + b.summary());
            case SessionEntry.CustomMessage cm -> Message.user(cm.content());
            default -> null;
        };
        if (base == null || edit == null) return base;
        return switch (base) {
            case Message.User u -> u.withContent(edit.replacement());
            case Message.Assistant a -> a.withContent(edit.replacement());
            case Message.ToolResult tr -> tr.withContent(edit.replacement());
            case Message.System s -> s;
        };
    }

    private static List<SessionEntry> pathToRoot(Map<String, SessionEntry> byId, String leafId) {
        List<SessionEntry> path = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        SessionEntry cur = byId.get(leafId);
        while (cur != null && seen.add(cur.id())) {
            path.add(cur);
            cur = cur.parentId() == null ? null : byId.get(cur.parentId());
        }
        Collections.reverse(path);
        return path;
    }

    /** Collision-free, time-ordered 80-bit entry ID (48-bit epoch ms + 32-bit random hex). */
    synchronized String newEntryId() {
        long nowMs = System.currentTimeMillis() & 0x0000_FFFF_FFFF_FFFFL;
        String id;
        do {
            id = String.format("%012x%08x", nowMs, ThreadLocalRandom.current().nextInt());
        } while (entries.containsKey(id));
        return id;
    }
}
