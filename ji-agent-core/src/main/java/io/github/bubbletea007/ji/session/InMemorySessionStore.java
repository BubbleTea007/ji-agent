package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Package-private atomic in-memory {@link SessionStore} implementation. */
final class InMemorySessionStore implements SessionStore {
    private final ConcurrentHashMap<String, SessionHeader> headers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<SessionEntry>> data = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> updatedAt = new ConcurrentHashMap<>();

    @Override
    public Optional<SessionHeader> loadHeader(String id) {
        Objects.requireNonNull(id, "sessionId");
        SessionHeader[] out = {null};
        data.compute(id, (k, list) -> {
            out[0] = headers.get(k);
            return list;
        });
        return Optional.ofNullable(out[0]);
    }

    @Override
    public void writeHeader(String id, SessionHeader header) {
        Objects.requireNonNull(id, "sessionId");
        Objects.requireNonNull(header, "header");
        data.compute(id, (k, list) -> {
            if (headers.putIfAbsent(k, header) == null) {
                updatedAt.putIfAbsent(k, header.timestamp());
            }
            return list;
        });
    }

    @Override
    public void updateHeader(String id, SessionHeader header) {
        Objects.requireNonNull(id, "sessionId");
        Objects.requireNonNull(header, "header");
        data.compute(id, (k, list) -> {
            headers.put(k, header);
            updatedAt.put(k, Instant.now());
            return list;
        });
    }

    @Override
    public Optional<Instant> lastUpdatedAt(String id) {
        return Optional.ofNullable(updatedAt.get(Objects.requireNonNull(id, "sessionId")));
    }

    @Override
    public SessionData loadSession(String id) {
        Objects.requireNonNull(id, "sessionId");
        SessionData[] out = new SessionData[1];
        data.compute(id, (k, list) -> {
            Optional<SessionHeader> header = Optional.ofNullable(headers.get(k));
            List<SessionEntry> copy = list == null ? List.of() : List.copyOf(list);
            out[0] = new SessionData(header, copy);
            return list;
        });
        return out[0];
    }

    @Override
    public void appendAll(String id, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(id, "sessionId");
        List<SessionEntry> copy = List.copyOf(Objects.requireNonNull(entries, "entries"));
        if (copy.isEmpty()) return;
        data.compute(id, (k, list) -> {
            List<SessionEntry> target = list != null ? list : new ArrayList<>();
            target.addAll(copy);
            updatedAt.put(k, copy.getLast().timestamp());
            return target;
        });
    }

    @Override
    public boolean supportsConditionalAppend() {
        return true;
    }

    @Override
    public boolean appendIfLeaf(String id, String expectedLeafId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(id, "sessionId");
        List<SessionEntry> copy = List.copyOf(Objects.requireNonNull(entries, "entries"));
        boolean[] appended = {false};
        data.compute(id, (k, list) -> {
            if (!matchesTail(list, expectedLeafId)) return list;
            if (copy.isEmpty()) {
                appended[0] = true;
                return list;
            }
            List<SessionEntry> target = list != null ? list : new ArrayList<>();
            target.addAll(copy);
            updatedAt.put(k, copy.getLast().timestamp());
            appended[0] = true;
            return target;
        });
        return appended[0];
    }

    @Override
    public void delete(String id) {
        Objects.requireNonNull(id, "sessionId");
        data.compute(id, (k, v) -> {
            headers.remove(k);
            updatedAt.remove(k);
            return null;
        });
    }

    @Override
    public Set<String> listIds() {
        Set<String> ids = new LinkedHashSet<>(headers.keySet());
        ids.addAll(data.keySet());
        return Set.copyOf(ids);
    }

    private static boolean matchesTail(List<SessionEntry> entries, String expectedLeafId) {
        if (entries == null || entries.isEmpty()) return expectedLeafId == null;
        return Objects.equals(entries.getLast().id(), expectedLeafId);
    }
}
