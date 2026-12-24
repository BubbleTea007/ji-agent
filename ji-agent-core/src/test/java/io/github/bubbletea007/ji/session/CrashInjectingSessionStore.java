package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.github.bubbletea007.ji.ai.JiException;

/**
 * Test double for crash-injection: delegates to an in-memory {@link SessionStore} and fails after a
 * configurable number of successful appends, leaving the committed prefix intact.
 *
 * <p>Batched appends are written entry-by-entry so a failure in the middle reproduces the
 * "valid prefix survives, tail is lost" behaviour of {@code JsonlSessionStore} self-healing.
 */
final class CrashInjectingSessionStore implements SessionStore {
    private final SessionStore delegate = SessionStore.inMemory();
    private int remainingAppends = Integer.MAX_VALUE;
    private int injectedCrashes;

    /** Allows {@code appends} successful writes, then fails every subsequent write. */
    CrashInjectingSessionStore failAfter(int appends) {
        this.remainingAppends = Math.max(0, appends);
        return this;
    }

    /** Restores the store to "no injected crash" for recovery assertions. */
    void heal() {
        this.remainingAppends = Integer.MAX_VALUE;
    }

    int injectedCrashes() {
        return injectedCrashes;
    }

    @Override
    public SessionData loadSession(String sessionId) {
        return delegate.loadSession(sessionId);
    }

    @Override
    public List<SessionEntry> load(String sessionId) {
        return delegate.load(sessionId);
    }

    @Override
    public void append(String sessionId, SessionEntry entry) {
        if (remainingAppends <= 0) {
            injectedCrashes++;
            throw new JiException(JiException.Code.SESSION, "injected crash before append");
        }
        remainingAppends--;
        delegate.append(sessionId, entry);
    }

    @Override
    public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        for (SessionEntry entry : entries) append(sessionId, entry);
    }

    @Override
    public void delete(String sessionId) {
        delegate.delete(sessionId);
    }

    @Override
    public Set<String> listIds() {
        return delegate.listIds();
    }

    @Override
    public Optional<SessionHeader> loadHeader(String sessionId) {
        return delegate.loadHeader(sessionId);
    }

    @Override
    public void writeHeader(String sessionId, SessionHeader header) {
        delegate.writeHeader(sessionId, header);
    }

    @Override
    public Optional<Instant> lastUpdatedAt(String sessionId) {
        return delegate.lastUpdatedAt(sessionId);
    }
}
