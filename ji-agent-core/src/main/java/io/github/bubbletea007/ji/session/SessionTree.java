package io.github.bubbletea007.ji.session;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Pure, lock-free, I/O-free append-only {@link SessionEntry} tree supporting branching,
 * non-destructive compaction projection, context edits, labels, and state restoration.
 */
final class SessionTree {
    record Projected(String entryId, Message message) {}

    private final LinkedHashMap<String, SessionEntry> entries = new LinkedHashMap<>();
    private String leafId;

    SessionTree(List<SessionEntry> initial) {
        if (initial != null) {
            for (SessionEntry e : initial) put(e);
        }
    }

    void put(SessionEntry entry) {
        entries.put(entry.id(), entry);
        leafId = entry.id();
    }

    boolean contains(String entryId) {
        return entryId != null && entries.containsKey(entryId);
    }

    SessionEntry get(String entryId) {
        return entries.get(entryId);
    }

    String leafId() {
        return leafId;
    }

    List<SessionEntry> entries() {
        return List.copyOf(entries.values());
    }

    List<SessionEntry> branch(String fromLeafId) {
        if (entries.isEmpty()) return List.of();
        return pathToRoot(fromLeafId != null ? fromLeafId : leafId);
    }

    Optional<String> sessionName() {
        List<SessionEntry> all = List.copyOf(entries.values());
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i) instanceof SessionEntry.Info info) {
                return Optional.ofNullable(info.name()).filter(s -> !s.isBlank());
            }
        }
        return Optional.empty();
    }

    Optional<String> label(String targetId) {
        return Optional.ofNullable(resolveLabels().get(targetId));
    }

    Map<String, String> labelsFor(Set<String> targetIds) {
        Map<String, String> filtered = new LinkedHashMap<>();
        resolveLabels().forEach((k, v) -> {
            if (targetIds.contains(k)) filtered.put(k, v);
        });
        return filtered;
    }

    Usage totalUsage() {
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

    Optional<SessionState.Snapshot> restoredStateSnapshot() {
        if (entries.isEmpty() || leafId == null) return Optional.empty();
        return restoredStateSnapshot(pathToRoot(leafId));
    }

    static Optional<SessionState.Snapshot> restoredStateSnapshot(List<SessionEntry> branch) {
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry e = branch.get(i);
            if (e instanceof SessionEntry.State se) return Optional.of(se.state());
            if (e instanceof SessionEntry.Compaction ce && ce.state() != null) return Optional.of(ce.state());
        }
        return Optional.empty();
    }

    String resolveFirstKeptId(List<Projected> projected, int idx) {
        if (idx == projected.size()) return null;
        String candidateId = projected.get(idx).entryId();
        if (idx == 0 && entries.get(candidateId) instanceof SessionEntry.Compaction prev) {
            return prev.firstKeptEntryId();
        }
        return candidateId;
    }

    List<Message> projectMessages() {
        return projectWithIds().stream().map(Projected::message).toList();
    }

    List<Projected> projectWithIds() {
        if (entries.isEmpty() || leafId == null) return List.of();
        List<SessionEntry> path = pathToRoot(leafId);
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

    /** Iterative post-order tree builder safe for arbitrarily deep linear sessions and cyclic parents. */
    List<SessionManager.TreeNode> tree() {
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

    /** Collision-free, time-ordered 80-bit entry ID (48-bit epoch ms + 32-bit random hex). */
    String newEntryId() {
        long nowMs = System.currentTimeMillis() & 0x0000_FFFF_FFFF_FFFFL;
        String id;
        do {
            id = String.format("%012x%08x", nowMs, ThreadLocalRandom.current().nextInt());
        } while (entries.containsKey(id));
        return id;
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

    private List<SessionEntry> pathToRoot(String startLeafId) {
        List<SessionEntry> path = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        SessionEntry cur = entries.get(startLeafId);
        while (cur != null && seen.add(cur.id())) {
            path.add(cur);
            cur = cur.parentId() == null ? null : entries.get(cur.parentId());
        }
        Collections.reverse(path);
        return path;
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
}
