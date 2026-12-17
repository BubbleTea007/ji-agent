package io.github.bubbletea007.ji.ai;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Deterministic in-memory {@link ChatModel} for unit tests. */
public final class FauxChatModel implements ChatModel {
    private final ModelInfo info;
    private final ConcurrentLinkedQueue<BiFunction<Prompt, ChatOptions, Message.Assistant>> queue =
            new ConcurrentLinkedQueue<>();
    private final CopyOnWriteArrayList<ChatModel.Request> requests = new CopyOnWriteArrayList<>();
    private volatile BiFunction<Prompt, ChatOptions, Message.Assistant> fallback;

    public FauxChatModel() {
        this(ModelInfo.of("faux", "faux-model"));
    }

    public FauxChatModel(ModelInfo info) {
        this.info = Objects.requireNonNull(info, "info");
    }

    public FauxChatModel enqueueText(String text) {
        return enqueue(assistantText(text));
    }

    public FauxChatModel enqueueToolCall(String id, String name, Map<String, Object> arguments) {
        return enqueue(new Message.Assistant(
                List.of(Content.toolCall(id, name, arguments)),
                info.provider(),
                info.id(),
                new Usage(10, 5, 0, 0, 0, 15),
                StopReason.TOOL_USE,
                null));
    }

    public FauxChatModel enqueue(Message.Assistant reply) {
        Message.Assistant nonNull = Objects.requireNonNull(reply, "reply");
        queue.add((c, o) -> nonNull);
        return this;
    }

    public FauxChatModel onRequest(BiFunction<Prompt, ChatOptions, Message.Assistant> responder) {
        this.fallback = Objects.requireNonNull(responder, "responder");
        return this;
    }

    public List<ChatModel.Request> requests() {
        return List.copyOf(requests);
    }

    public Message.Assistant assistantText(String text) {
        return new Message.Assistant(
                text == null || text.isEmpty() ? List.of() : List.of(Content.text(text)),
                info.provider(),
                info.id(),
                new Usage(10, 5, 0, 0, 0, 15),
                StopReason.STOP,
                null);
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    @Override
    public Message.Assistant chat(
            ChatModel.Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        Prompt prompt = request.prompt();
        ChatOptions opts = request.options();
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        cancel.throwIfCancelled();
        requests.add(new ChatModel.Request(info, prompt, opts, request.sessionId()));
        Consumer<AssistantEvent> emit = onEvent == null ? e -> {} : onEvent;
        BiFunction<Prompt, ChatOptions, Message.Assistant> fn = queue.poll();
        if (fn == null) fn = fallback;
        if (fn == null) throw new IllegalStateException("FauxChatModel has no scripted response");
        Message.Assistant reply = fn.apply(prompt, opts);
        for (Content b : reply.content()) {
            cancel.throwIfCancelled();
            switch (b) {
                case Content.Text t -> {
                    if (!t.text().isEmpty()) emit.accept(new AssistantEvent.TextDelta(t.text()));
                }
                case Content.Thinking th -> {
                    if (!th.thinking().isEmpty()) emit.accept(new AssistantEvent.ThinkingDelta(th.thinking()));
                }
                case Content.ToolCall tc -> emit.accept(new AssistantEvent.ToolCallEnd(tc));
                case Content.Image ignored -> {}
                case Content.Document ignored -> {}
            }
        }
        return reply;
    }
}
