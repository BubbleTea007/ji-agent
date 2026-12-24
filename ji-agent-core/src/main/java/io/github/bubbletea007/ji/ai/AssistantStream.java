package io.github.bubbletea007.ji.ai;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Package-private accumulator for streamed text, thinking, tool calls, usage, stop status, and errors. */
final class AssistantStream {
    private final Consumer<AssistantEvent> emit;
    private final List<Content> blocks = new ArrayList<>();
    private final Map<Integer, ToolSlot> tools = new LinkedHashMap<>();
    private final Set<Integer> closedTools = new HashSet<>();
    private StringBuilder activeText;
    private StringBuilder activeThinking;
    private StringBuilder thinkingSig;
    private String model;
    private Usage usage = Usage.ZERO;
    private String stopStatus;
    private boolean sawTerminalSignal;
    private String error;
    private StringBuilder refusalText;
    private boolean hasToolCall;
    private int nextSyntheticToolIndex;

    AssistantStream(String model, Consumer<AssistantEvent> emit) {
        this.emit = emit == null ? event -> {} : emit;
        model(model);
    }

    void model(String model) {
        if (model != null && !model.isBlank()) this.model = model;
    }

    Usage usage() {
        return usage;
    }

    void usage(Usage usage) {
        if (usage != null) this.usage = usage;
    }

    void stopStatus(String status) {
        if (status != null && !status.isBlank()) {
            this.stopStatus = status;
            this.sawTerminalSignal = true;
        }
    }

    void markDone() {
        this.sawTerminalSignal = true;
    }

    void error(String message) {
        if (message != null && !message.isBlank()) this.error = message;
    }

    void refusal(String delta) {
        if (delta == null || delta.isEmpty()) return;
        if (refusalText == null) refusalText = new StringBuilder();
        refusalText.append(delta);
        if (stopStatus == null || stopStatus.isBlank()) {
            stopStatus = "refusal";
        }
        sawTerminalSignal = true;
    }

    void text(String delta) {
        if (delta == null || delta.isEmpty()) return;
        flushThinking();
        if (activeText == null) activeText = new StringBuilder();
        activeText.append(delta);
        emit.accept(new AssistantEvent.TextDelta(delta));
    }

    void startThinking() {
        flushText();
        if (activeThinking == null) activeThinking = new StringBuilder();
    }

    void thinking(String delta) {
        if (delta == null || delta.isEmpty()) return;
        startThinking();
        activeThinking.append(delta);
        emit.accept(new AssistantEvent.ThinkingDelta(delta));
    }

    /** Sets (replaces) the thinking signature metadata; returns {@code true} if applied to an active thinking block. */
    boolean setThinkingSignature(String signature) {
        if (activeThinking == null || signature == null) return false;
        thinkingSig = new StringBuilder(signature);
        return true;
    }

    /** Appends an incremental thinking signature chunk (e.g. Anthropic {@code signature_delta}). */
    void appendThinkingSignature(String delta) {
        if (activeThinking == null || delta == null || delta.isEmpty()) return;
        if (thinkingSig == null) thinkingSig = new StringBuilder();
        thinkingSig.append(delta);
    }

    void redactedThinking(String data) {
        flushPending();
        blocks.add(new Content.Thinking("[Reasoning redacted]", data, true));
    }

    void openTool(int index, String id, String name) {
        if (closedTools.contains(index)) return;
        String fallbackId = "call_" + index;
        ToolSlot slot =
                tools.computeIfAbsent(index, k -> new ToolSlot(id == null || id.isEmpty() ? fallbackId : id, name));
        if (id != null && !id.isEmpty() && (slot.id.isEmpty() || slot.id.equals(fallbackId))) {
            slot.id = id;
        }
        if (slot.name.isEmpty() && name != null && !name.isEmpty()) slot.name = name;
    }

    /**
     * Seals earlier open tool slots ({@code slotIdx < index}) whose accumulated arguments already
     * form a complete JSON object, preserving early streaming event fidelity on OpenAI Chat Completions streams.
     */
    void closeCompletedToolsBefore(int index) {
        List<Integer> ready = null;
        for (var entry : tools.entrySet()) {
            int slotIdx = entry.getKey();
            if (slotIdx < index) {
                ToolSlot slot = entry.getValue();
                if (!slot.name.isEmpty() && JsonCodec.tryParseObject(slot.args.toString()) != null) {
                    if (ready == null) ready = new ArrayList<>();
                    ready.add(slotIdx);
                }
            }
        }
        if (ready != null) {
            for (int slotIdx : ready) closeTool(slotIdx, null);
        }
    }

    void toolDelta(int index, String delta) {
        ToolSlot slot = tools.get(index);
        if (slot == null || delta == null || delta.isEmpty()) return;
        slot.args.append(delta);
        emit.accept(new AssistantEvent.ToolCallDelta(slot.id, slot.name, delta));
    }

    void closeTool(int index, String overrideArguments) {
        closeTool(index, overrideArguments, false);
    }

    private void closeTool(int index, String overrideArguments, boolean allowTruncatedArgs) {
        ToolSlot slot = tools.remove(index);
        if (slot == null) return;
        closedTools.add(index);
        flushPending();
        String rawArgs = overrideArguments != null ? overrideArguments : slot.args.toString();
        Map<String, Object> parsed;
        if (rawArgs == null || rawArgs.isBlank()) {
            parsed = Map.of();
        } else {
            Map<String, Object> maybe = JsonCodec.tryParseObject(rawArgs);
            if (maybe != null) {
                parsed = maybe;
            } else if (allowTruncatedArgs) {
                parsed = Map.of();
            } else {
                throw new JiException(
                        JiException.Code.INVALID_JSON, "Malformed tool call arguments for '" + slot.name + "'");
            }
        }
        Content.ToolCall call = new Content.ToolCall(slot.id, slot.name, parsed);
        blocks.add(call);
        hasToolCall = true;
        emit.accept(new AssistantEvent.ToolCallEnd(call));
    }

    /** Appends a complete tool call emitted in a single frame (e.g. Gemini {@code functionCall}). */
    void addToolCall(String id, String name, Map<String, Object> arguments) {
        flushPending();
        int idx = nextSyntheticToolIndex++;
        String effectiveId = (id == null || id.isBlank()) ? "call_" + idx : id;
        Content.ToolCall call = new Content.ToolCall(effectiveId, name == null ? "" : name, arguments);
        blocks.add(call);
        hasToolCall = true;
        emit.accept(new AssistantEvent.ToolCallEnd(call));
    }

    /** Closes any tool slot at {@code index}, or flushes the active text/thinking block if none. */
    void closeBlock(int index) {
        if (tools.containsKey(index)) closeTool(index, null);
        else flushPending();
    }

    Message.Assistant finish(String provider) {
        String effectiveError = error != null ? error : (refusalText != null ? refusalText.toString() : null);
        if (!sawTerminalSignal && effectiveError == null) {
            throw JiException.retryable(
                    JiException.Code.PROVIDER,
                    "Upstream SSE stream from " + provider + " ended prematurely without completion signal",
                    null,
                    null);
        }
        StopReason reason = stopReason(stopStatus);
        boolean allowTruncated = reason == StopReason.LENGTH;
        new ArrayList<>(tools.keySet()).forEach(i -> closeTool(i, null, allowTruncated));
        flushPending();
        reason = refusalText != null
                        && (stopStatus == null || "stop".equals(stopStatus) || "completed".equals(stopStatus))
                ? StopReason.REFUSAL
                : stopReason(stopStatus);
        String errMsg = effectiveError != null
                ? effectiveError
                : ((reason == StopReason.ERROR || reason == StopReason.REFUSAL)
                        ? provider + " stopped: " + stopStatus
                        : null);
        return new Message.Assistant(blocks, provider, model, usage, reason, errMsg);
    }

    private void flushPending() {
        flushText();
        flushThinking();
    }

    private void flushText() {
        if (activeText != null) {
            blocks.add(Content.text(activeText.toString()));
            activeText = null;
        }
    }

    private void flushThinking() {
        if (activeThinking != null) {
            blocks.add(new Content.Thinking(
                    activeThinking.toString(), thinkingSig == null ? null : thinkingSig.toString(), false));
            activeThinking = null;
            thinkingSig = null;
        }
    }

    private StopReason stopReason(String value) {
        String status = value == null ? "" : value;
        return switch (status) {
            case "", "stop", "completed", "end_turn" -> hasToolCall ? StopReason.TOOL_USE : StopReason.STOP;
            case "length", "max_tokens" -> StopReason.LENGTH;
            case "tool_calls", "function_call", "tool_use" -> StopReason.TOOL_USE;
            case "content_filter", "refusal" -> StopReason.REFUSAL;
            case "error" -> StopReason.ERROR;
            default -> hasToolCall ? StopReason.TOOL_USE : StopReason.STOP;
        };
    }

    private static final class ToolSlot {
        String id;
        String name;
        final StringBuilder args = new StringBuilder();

        ToolSlot(String id, String name) {
            this.id = id == null ? "" : id;
            this.name = name == null ? "" : name;
        }
    }
}
