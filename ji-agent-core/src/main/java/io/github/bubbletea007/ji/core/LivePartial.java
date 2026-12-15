package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

/** Package-private thread-safe accumulator for in-flight assistant message streaming snapshots. */
final class LivePartial {
    private final String provider;
    private final String model;
    private final StringBuilder thinking = new StringBuilder();
    private final StringBuilder text = new StringBuilder();
    private final List<Content.ToolCall> toolCalls = new ArrayList<>();

    LivePartial(String provider, String model) {
        this.provider = provider;
        this.model = model;
    }

    synchronized void apply(AssistantEvent event) {
        switch (event) {
            case AssistantEvent.ThinkingDelta(var d) -> thinking.append(d);
            case AssistantEvent.TextDelta(var d) -> text.append(d);
            case AssistantEvent.ToolCallEnd(var tc) -> toolCalls.add(tc);
            case AssistantEvent.ToolCallDelta ignored -> {}
        }
    }

    synchronized Message.Assistant snapshot() {
        List<Content> blocks = new ArrayList<>(2 + toolCalls.size());
        if (!thinking.isEmpty()) blocks.add(Content.thinking(thinking.toString()));
        if (!text.isEmpty()) blocks.add(Content.text(text.toString()));
        blocks.addAll(toolCalls);
        return new Message.Assistant(blocks, provider, model, Usage.ZERO, StopReason.STOP, null);
    }
}
