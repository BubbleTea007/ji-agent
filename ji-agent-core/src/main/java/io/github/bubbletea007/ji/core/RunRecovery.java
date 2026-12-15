package io.github.bubbletea007.ji.core;

import java.util.Objects;

/**
 * Pure recovery classifier and continuation planner over a raw-branch {@link SessionCheckpoint.View}.
 *
 * <p>Durability is best-effort prefix preservation and tool execution recovery is at-least-once:
 * unpaired or unsealed work may be executed again after a crash. This class never assumes
 * exactly-once execution or cross-host fencing.
 */
public final class RunRecovery {
    public enum State {
        IDLE,
        SUSPENDED,
        INTERRUPTED
    }

    public enum ResumeMode {
        DIRECT,
        DRAIN_QUEUED,
        REJECT
    }

    private RunRecovery() {}

    public static State state(SessionCheckpoint.View view) {
        Objects.requireNonNull(view, "view");
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.SUSPENDED) {
            return State.SUSPENDED;
        }
        if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.CLAIMED) {
            return State.INTERRUPTED;
        }
        if (!view.unpairedToolCalls().isEmpty()) return State.INTERRUPTED;
        return switch (view.tailKind()) {
            case EMPTY, ASSISTANT -> State.IDLE;
            case USER -> State.INTERRUPTED;
            case TOOL_RESULT -> view.sealedByCompletedCheckpoint() ? State.IDLE : State.INTERRUPTED;
        };
    }

    /**
     * Decides how {@code resume()} must continue without inspecting queues. {@code DRAIN_QUEUED}
     * callers attempt to drain steering/follow-up after claiming the session lifecycle and reject if
     * no queued input is available.
     */
    public static ResumeMode resumeMode(SessionCheckpoint.View view) {
        State state = state(view);
        if (state == State.SUSPENDED) return ResumeMode.REJECT;
        SessionCheckpoint checkpoint = view.checkpoint();
        if (state == State.INTERRUPTED) {
            if (checkpoint != null && checkpoint.phase() == SessionCheckpoint.Phase.CLAIMED) {
                return ResumeMode.REJECT;
            }
            if (!view.unpairedToolCalls().isEmpty()) return ResumeMode.REJECT;
            if (view.tailKind() == SessionCheckpoint.View.TailKind.USER) return ResumeMode.DIRECT;
            if (view.tailKind() == SessionCheckpoint.View.TailKind.TOOL_RESULT && !view.sealedByCompletedCheckpoint()) {
                return ResumeMode.DIRECT;
            }
            return ResumeMode.REJECT;
        }
        return switch (view.tailKind()) {
            case ASSISTANT -> ResumeMode.DRAIN_QUEUED;
            case TOOL_RESULT -> view.sealedByCompletedCheckpoint() ? ResumeMode.DRAIN_QUEUED : ResumeMode.REJECT;
            case EMPTY, USER -> ResumeMode.REJECT;
        };
    }

    /** A fork boundary must not contain an active claim/suspension or a dangling tool call. */
    public static boolean isForkSafe(SessionCheckpoint.View view) {
        Objects.requireNonNull(view, "view");
        SessionCheckpoint checkpoint = view.checkpoint();
        if (checkpoint != null
                && (checkpoint.phase() == SessionCheckpoint.Phase.SUSPENDED
                        || checkpoint.phase() == SessionCheckpoint.Phase.CLAIMED)) {
            return false;
        }
        return view.unpairedToolCalls().isEmpty();
    }
}
