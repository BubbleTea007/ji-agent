package io.github.bubbletea007.ji.session;

import java.util.Objects;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.SessionState;

/**
 * Read-only session lifecycle events emitted by {@link SessionManager}, symmetric to
 * {@link io.github.bubbletea007.ji.core.AgentEvent} in {@code ji.core}.
 *
 * <p>Ordering contract: {@link Started} is always emitted before {@link StateChanged} with
 * {@link StateSource#RESTORE}. On {@link SessionManager#fork}, events fire in the fixed order:
 * {@link Started} ({@link StartReason#FORK}) → optional {@link StateChanged} ({@code RESTORE}) →
 * {@link Forked}.
 *
 * <p>New capabilities arrive as new {@code permits} subtypes; existing record components are frozen.
 * Exhaustive switches in consumers must keep a {@code default} branch.
 */
public sealed interface SessionEvent
        permits SessionEvent.Started,
                SessionEvent.Closed,
                SessionEvent.StateChanged,
                SessionEvent.Compacted,
                SessionEvent.CompactFailed,
                SessionEvent.TreeNavigated,
                SessionEvent.Forked,
                SessionEvent.Reset,
                SessionEvent.Renamed,
                SessionEvent.Evicted {

    /**
     * Composable, fault-isolated {@link SessionEvent} observer, symmetric to
     * {@link io.github.bubbletea007.ji.core.AgentEvent.Listener}. Thrown {@link RuntimeException}s
     * are isolated so observers can never alter session operations.
     */
    @FunctionalInterface
    interface Listener extends Consumer<SessionEvent> {
        Listener NONE = SafeSessionListener.NONE;

        @Override
        default Listener andThen(Consumer<? super SessionEvent> next) {
            Listener right = safe(Objects.requireNonNull(next, "next"));
            if (this == NONE) return right;
            if (right == NONE) return this;
            Listener left = safe(this);
            return (SafeSessionListener) event -> {
                left.accept(event);
                right.accept(event);
            };
        }

        static Listener safe(Consumer<? super SessionEvent> listener) {
            return safe(listener, null);
        }

        static Listener safe(Consumer<? super SessionEvent> listener, Consumer<Throwable> onError) {
            if (listener == null || listener == NONE) return NONE;
            if (listener instanceof SafeSessionListener safe && onError == null) return safe;
            return (SafeSessionListener) event -> {
                if (event == null) return;
                try {
                    listener.accept(event);
                } catch (RuntimeException err) {
                    if (onError != null) {
                        try {
                            onError.accept(err);
                        } catch (RuntimeException ignored) {
                            // Observers and diagnostic handlers must never alter session operations.
                        }
                    }
                }
            };
        }
    }

    enum StartReason {
        NEW,
        RESUME,
        FORK
    }

    enum StateSource {
        SET,
        RESTORE
    }

    record Started(AgentSession session, StartReason reason) implements SessionEvent {}

    record Closed(AgentSession session) implements SessionEvent {}

    /** Emitted when an idle session is evicted from the active table; never a user-visible close. */
    record Evicted(AgentSession session) implements SessionEvent {}

    record StateChanged(String sessionId, SessionState previous, SessionState current, StateSource source)
            implements SessionEvent {}

    record Compacted(String sessionId, SessionEntry.Compaction entry, Compaction compaction, boolean fromInterceptor)
            implements SessionEvent {}

    record CompactFailed(String sessionId, Throwable error, boolean fromInterceptor) implements SessionEvent {}

    record TreeNavigated(
            AgentSession session, String oldLeafId, String newLeafId, String summary, boolean fromInterceptor)
            implements SessionEvent {}

    record Forked(AgentSession source, AgentSession forked, String fromEntryId) implements SessionEvent {}

    record Reset(String sessionId) implements SessionEvent {}

    record Renamed(AgentSession session, String name) implements SessionEvent {}
}

@FunctionalInterface
interface SafeSessionListener extends SessionEvent.Listener {
    SafeSessionListener NONE = event -> {};
}
