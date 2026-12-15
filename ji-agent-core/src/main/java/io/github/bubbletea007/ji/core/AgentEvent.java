package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;

/**
 * Pure agent-loop lifecycle events emitted across an execution.
 *
 * <p>Each run emits one {@link AgentStart} and one terminal {@link AgentEnd} or
 * {@link AgentFailed}. Each started turn emits one {@link TurnStart} and one matching
 * {@link TurnEnd}. Peer-to-peer transfers emit {@link Handoff}.
 *
 * <p>Evolution contract: new lifecycle events arrive as new {@code permits} subtypes; existing
 * record components are frozen; exhaustive switches must keep a {@code default} branch.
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
                AgentEvent.Handoff,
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
            return safe(listener, null);
        }

        static Listener safe(Consumer<? super AgentEvent> listener, Consumer<Throwable> onError) {
            if (listener == null || listener == NONE) return NONE;
            if (listener instanceof SafeListener safe && (onError == null || onError == safe.errorHandler())) {
                return safe;
            }
            return new SafeListener() {
                @Override
                public Consumer<Throwable> errorHandler() {
                    return onError;
                }

                @Override
                public void accept(AgentEvent event) {
                    if (event == null) return;
                    try {
                        listener.accept(event);
                    } catch (RuntimeException err) {
                        if (onError != null) {
                            try {
                                onError.accept(err);
                            } catch (RuntimeException ignored) {
                                // Observers and diagnostic handlers must never alter run outcomes.
                            }
                        }
                    }
                }
            };
        }
    }

    record AgentStart(String sessionId) implements AgentEvent {}

    record TurnStart(int turn) implements AgentEvent {}

    record MessageStart(Message message) implements AgentEvent {
        public MessageStart {
            Objects.requireNonNull(message, "message");
        }
    }

    record MessageUpdate(AssistantEvent delta) implements AgentEvent {
        public MessageUpdate {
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

    /** Emitted when a handoff tool transfers session control from {@code from} to {@code to}. */
    record Handoff(Agent from, Agent to, String toolName, String reason, int handoffCount) implements AgentEvent {
        public Handoff {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(toolName, "toolName");
            reason = reason == null ? "" : reason;
        }
    }

    record TurnEnd(int turn, Message.Assistant assistant, List<Message.ToolResult> toolResults) implements AgentEvent {
        public TurnEnd {
            toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        }
    }

    record AgentEnd(AgentResponse response) implements AgentEvent {}

    record AgentFailed(Throwable error) implements AgentEvent {
        public AgentFailed {
            Objects.requireNonNull(error, "error");
        }
    }
}

@FunctionalInterface
interface SafeListener extends AgentEvent.Listener {
    SafeListener NONE = event -> {};

    default Consumer<Throwable> errorHandler() {
        return null;
    }
}
