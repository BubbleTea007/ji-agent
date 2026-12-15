package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Package-private linear append-only entry tape with O(1) entry lookup, non-destructive compaction
 * projection, and prefix slicing for {@link SessionManager#fork}.
 */
final class SessionTape {
    record Projected(String entryId, Message message) {}

    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, Integer> indexById = new HashMap<>();

    SessionTape(List<SessionEntry> initial) {
        if (initial != null) {
            for (SessionEntry entry : initial) put(entry);
        }
    }

    void put(SessionEntry entry) {
        Integer existing = indexById.get(entry.id());
        if (existing != null) {
            entries.set(existing, entry);
        } else {
            indexById.put(entry.id(), entries.size());
            entries.add(entry);
        }
    }

    void clear() {
        entries.clear();
        indexById.clear();
    }

    boolean contains(String id) {
        return id != null && indexById.containsKey(id);
    }

    String leafId() {
        return entries.isEmpty() ? null : entries.getLast().id();
    }

    List<SessionEntry> entries() {
        return List.copyOf(entries);
    }

    /** Returns the prefix up to and including {@code upToEntryId}, or all entries if {@code null}. */
    List<SessionEntry> prefix(String upToEntryId) {
        if (upToEntryId == null) return List.copyOf(entries);
        Integer idx = indexById.get(upToEntryId);
        if (idx == null) return List.of();
        return List.copyOf(entries.subList(0, idx + 1));
    }

    String newEntryId() {
        for (int i = 0; i < 64; i++) {
            String candidate = UUID.randomUUID().toString().substring(0, 8);
            if (!indexById.containsKey(candidate)) return candidate;
        }
        return UUID.randomUUID().toString();
    }

    Usage totalUsage() {
        Usage total = Usage.ZERO;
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
        for (int i = slice.size() - 1; i >= 0; i--) {
            SessionEntry e = slice.get(i);
            if (e instanceof SessionEntry.State s) return Optional.of(s.state());
            if (e instanceof SessionEntry.Compaction c && c.state() != null) return Optional.of(c.state());
        }
        return Optional.empty();
    }

    /**
     * Resolves the first kept entry id for a compaction splitting at {@code keepFromIndex}.
     * Properly handles re-compaction when index 0 is a previous {@link SessionEntry.Compaction}
     * whose {@code firstKeptEntryId} was {@code null} (avoiding silent loss of subsequent messages).
     */
    String resolveFirstKeptId(List<Projected> projected, int keepFromIndex) {
        if (keepFromIndex >= projected.size()) return null;
        String candidateId = projected.get(keepFromIndex).entryId();
        Integer candidateIdx = indexById.get(candidateId);
        if (candidateIdx != null && entries.get(candidateIdx) instanceof SessionEntry.Compaction prev) {
            if (prev.firstKeptEntryId() != null) return prev.firstKeptEntryId();
            // Prior compaction kept nothing before itself; keep the first projected entry after it (if any).
            return keepFromIndex + 1 < projected.size()
                    ? projected.get(keepFromIndex + 1).entryId()
                    : null;
        }
        return candidateId;
    }

    List<Message> projectMessages() {
        return projectWithIds().stream().map(Projected::message).toList();
    }

    List<Projected> projectWithIds() {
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
}
