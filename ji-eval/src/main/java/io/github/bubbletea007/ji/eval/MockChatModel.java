package io.github.bubbletea007.ji.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

/**
 * Thread-safe, deterministic {@link ChatModel} stub for unit tests, integration tests, and
 * repeatable agent evaluation runs without live network calls.
 */
public final class MockChatModel implements ChatModel {
    private static final ModelInfo DEFAULT_INFO = new ModelInfo("mock", "mock-1", 128_000, true);
    private static final Usage DEFAULT_USAGE = new Usage(10, 5, 0, 0, 0, 15);

    private final ModelInfo info;
    private final ConcurrentLinkedQueue<Step> queue = new ConcurrentLinkedQueue<>();
    private final CopyOnWriteArrayList<Request> recordedRequests = new CopyOnWriteArrayList<>();
    private volatile BiFunction<Prompt, ChatOptions, Message.Assistant> fallbackHandler;

    private sealed interface Step {
        record Reply(Message.Assistant message) implements Step {}

        record Failure(RuntimeException error) implements Step {}
    }

    private MockChatModel(ModelInfo info) {
        this.info = Objects.requireNonNull(info, "info");
    }

    public static MockChatModel create() {
        return new MockChatModel(DEFAULT_INFO);
    }

    public static MockChatModel of(ModelInfo info) {
        return new MockChatModel(info);
    }

    public MockChatModel enqueueText(String text) {
        return enqueueReply(new Message.Assistant(
                List.of(Content.text(text == null ? "" : text)),
                info.provider(),
                info.id(),
                DEFAULT_USAGE,
                StopReason.STOP,
                null));
    }

    public MockChatModel enqueueThinking(String thinking, String text) {
        List<Content> blocks = new ArrayList<>(2);
        if (thinking != null && !thinking.isEmpty()) blocks.add(Content.thinking(thinking));
        if (text != null && !text.isEmpty()) blocks.add(Content.text(text));
        return enqueueReply(
                new Message.Assistant(blocks, info.provider(), info.id(), DEFAULT_USAGE, StopReason.STOP, null));
    }

    public MockChatModel enqueueToolCall(String id, String name, Map<String, Object> arguments) {
        return enqueueToolCalls(Content.toolCall(id, name, arguments == null ? Map.of() : arguments));
    }

    public MockChatModel enqueueToolCalls(Content.ToolCall... calls) {
        Objects.requireNonNull(calls, "calls");
        List<Content> blocks = new ArrayList<>(calls.length);
        for (Content.ToolCall call : calls) blocks.add(Objects.requireNonNull(call, "call"));
        return enqueueReply(
                new Message.Assistant(blocks, info.provider(), info.id(), DEFAULT_USAGE, StopReason.TOOL_USE, null));
    }

    public MockChatModel enqueueStructured(Object value) {
        return enqueueText(JsonCodec.write(Objects.requireNonNull(value, "value")));
    }

    public MockChatModel enqueueReply(Message.Assistant reply) {
        queue.add(new Step.Reply(Objects.requireNonNull(reply, "reply")));
        return this;
    }

    public MockChatModel enqueueError(RuntimeException error) {
        queue.add(new Step.Failure(Objects.requireNonNull(error, "error")));
        return this;
    }

    /** Registers a dynamic fallback handler invoked whenever the scripted queue is empty. */
    public MockChatModel onRequest(BiFunction<Prompt, ChatOptions, Message.Assistant> handler) {
        this.fallbackHandler = handler;
        return this;
    }

    public List<Request> requests() {
        return List.copyOf(recordedRequests);
    }

    public int callCount() {
        return recordedRequests.size();
    }

    public Request lastRequest() {
        if (recordedRequests.isEmpty()) throw new IllegalStateException("No requests recorded yet");
        return recordedRequests.getLast();
    }

    public MockChatModel reset() {
        queue.clear();
        recordedRequests.clear();
        fallbackHandler = null;
        return this;
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    @Override
    public Message.Assistant chat(Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        if (cancellation != null) cancellation.throwIfCancelled();
        recordedRequests.add(request);

        Step step = queue.poll();
        Message.Assistant reply;
        if (step instanceof Step.Failure(RuntimeException error)) {
            throw error;
        } else if (step instanceof Step.Reply(Message.Assistant msg)) {
            reply = msg;
        } else if (fallbackHandler != null) {
            reply = Objects.requireNonNull(
                    fallbackHandler.apply(request.prompt(), request.options()),
                    "MockChatModel fallback handler returned null");
        } else {
            throw new IllegalStateException(
                    "MockChatModel queue exhausted after " + recordedRequests.size() + " call(s)");
        }

        emitReply(reply, onEvent);
        return reply;
    }

    static void emitReply(Message.Assistant reply, Consumer<AssistantEvent> onEvent) {
        if (onEvent == null || reply == null) return;
        for (Content block : reply.content()) {
            if (block instanceof Content.Thinking t && !t.thinking().isEmpty()) {
                onEvent.accept(new AssistantEvent.ThinkingDelta(t.thinking()));
            } else if (block instanceof Content.Text t && !t.text().isEmpty()) {
                onEvent.accept(new AssistantEvent.TextDelta(t.text()));
            } else if (block instanceof Content.ToolCall tc) {
                onEvent.accept(new AssistantEvent.ToolCallEnd(tc));
            }
        }
    }
}
