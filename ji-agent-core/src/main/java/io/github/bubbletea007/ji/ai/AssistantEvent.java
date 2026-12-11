package io.github.bubbletea007.ji.ai;

import java.util.Objects;

/**
 * Lightweight immutable streaming delta events pushed directly by {@code ChatModel.chat(...)}.
 *
 * <p>Evolution contract: new delta kinds arrive as new {@code permits} subtypes; existing record
 * components are frozen; exhaustive switches must keep a {@code default} branch.
 */
public sealed interface AssistantEvent
        permits AssistantEvent.TextDelta,
                AssistantEvent.ThinkingDelta,
                AssistantEvent.ToolCallDelta,
                AssistantEvent.ToolCallEnd {

    record TextDelta(String delta) implements AssistantEvent {
        public TextDelta {
            delta = delta == null ? "" : delta;
        }
    }

    record ThinkingDelta(String delta) implements AssistantEvent {
        public ThinkingDelta {
            delta = delta == null ? "" : delta;
        }
    }

    record ToolCallDelta(String id, String name, String delta) implements AssistantEvent {}

    record ToolCallEnd(Content.ToolCall toolCall) implements AssistantEvent {
        public ToolCallEnd {
            Objects.requireNonNull(toolCall, "toolCall");
        }
    }
}
