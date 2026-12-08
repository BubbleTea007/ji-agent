package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;

/**
 * Pure agent-loop lifecycle events emitted across an execution (aligned with Pi's {@code pi-agent-core}).
 *
 * <p>Execution contract: each agent loop emits one {@link AgentStart} and one terminal
 * {@link AgentEnd} or {@link AgentFailed}. Each started turn emits one {@link TurnStart} and one
 * matching {@link TurnEnd} (even on error or abort; failures prior to {@link TurnStart} do not emit
 * a dangling {@link TurnEnd}). Session-level lifecycle events belong exclusively to
 * {@code SessionEvent}.
 */
public sealed interface AgentEvent
        permits AgentEvent.AgentStart,
                AgentEvent.TurnStart,
                AgentEvent.MessageStart,
                AgentEvent.MessageUpdate,
                AgentEvent.MessageEnd,
                AgentEvent.ToolExecutionStart,
                AgentEvent.ToolExecutionProgress,
                AgentEvent.ToolExecutionEnd,
                AgentEvent.TurnEnd,
                AgentEvent.AgentEnd,
                AgentEvent.AgentFailed {

    /**
     * Composable, fault-isolated {@link AgentEvent} observer. Thrown {@link RuntimeException}s are
     * isolated so observers can never alter run outcomes.
     */
    @FunctionalInterface
    interface Listener extends Consumer<AgentEvent> {
        Listener NONE = SafeListener.NONE;

        @Override
        default Listener andThen(Consumer<? super AgentEvent> next) {
            Listener right = safe(Objects.requireNonNull(next, "next"));
            if (this == NONE) return right;
            if (right == NONE) return this;
            Listener left = safe(this);
            return (SafeListener) event -> {
                left.accept(event);
                right.accept(event);
            };
        }

        static Listener safe(Consumer<? super AgentEvent> listener) {
            if (listener == null || listener == NONE) return NONE;
            if (listener instanceof SafeListener safe) return safe;
            return (SafeListener) event -> {
                if (event == null) return;
                try {
                    listener.accept(event);
                } catch (RuntimeException ignored) {
                    // Observers must never alter run outcomes.
                }
            };
        }
    }

    record AgentStart(String sessionId) implements AgentEvent {}

    record TurnStart(int turn) implements AgentEvent {}

    /** Emitted when a message begins streaming (assistant) or is about to be committed (user/toolResult). */
    record MessageStart(Message message) implements AgentEvent {
        public MessageStart {
            Objects.requireNonNull(message, "message");
        }
    }

    /** Emitted during assistant streaming with an immutable point-in-time {@link #partial()} snapshot and {@link #delta()}. */
    record MessageUpdate(Message.Assistant partial, AssistantEvent delta) implements AgentEvent {
        public MessageUpdate {
            Objects.requireNonNull(partial, "partial");
            Objects.requireNonNull(delta, "delta");
        }
    }

    record MessageEnd(Message message) implements AgentEvent {
        public MessageEnd {
            Objects.requireNonNull(message, "message");
        }
    }

    record ToolExecutionStart(Content.ToolCall toolCall, String parentToolCallId) implements AgentEvent {
        public ToolExecutionStart(Content.ToolCall toolCall) {
            this(toolCall, null);
        }
    }

    record ToolExecutionProgress(Content.ToolCall toolCall, ToolResult update, String parentToolCallId)
            implements AgentEvent {
        public ToolExecutionProgress(Content.ToolCall toolCall, ToolResult update) {
            this(toolCall, update, null);
        }
    }

    record ToolExecutionEnd(Content.ToolCall toolCall, ToolResult result, long durationMs, String parentToolCallId)
            implements AgentEvent {
        public ToolExecutionEnd(Content.ToolCall toolCall, ToolResult result, long durationMs) {
            this(toolCall, result, durationMs, null);
        }
    }

    record TurnEnd(int turn, Message.Assistant assistant, List<Message.ToolResult> toolResults) implements AgentEvent {
        public TurnEnd {
            toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        }
    }

    record AgentEnd(AgentResponse response) implements AgentEvent {}

    /** Terminal event for an agent loop that throws. Never emitted together with {@link AgentEnd}. */
    record AgentFailed(Throwable error) implements AgentEvent {
        public AgentFailed {
            Objects.requireNonNull(error, "error");
        }
    }
}

@FunctionalInterface
interface SafeListener extends AgentEvent.Listener {
    SafeListener NONE = event -> {};
}
