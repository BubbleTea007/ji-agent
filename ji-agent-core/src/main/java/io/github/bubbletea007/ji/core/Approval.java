package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.JsonCodec;

/**
 * Human-in-the-loop approval gate implementing {@link AgentInterceptor} for global or per-request
 * attachment.
 */
public final class Approval implements AgentInterceptor {
    public static final SignalBus.Key<Decision> SIGNAL = SignalBus.Key.of("ji.tool.approval", Decision.class);

    public record Request(
            String requestId,
            String sessionId,
            String toolCallId,
            String parentToolCallId,
            String toolName,
            Map<String, Object> arguments,
            AgentTool.Annotations annotations) {
        public Request {
            arguments = JsonCodec.immutableMap(arguments);
            annotations = annotations == null ? AgentTool.Annotations.DEFAULT : annotations;
        }
    }

    @FunctionalInterface
    public interface Handler {
        Decision review(Request request, CancellationToken cancellation);
    }

    public sealed interface Decision permits Decision.Approved, Decision.Denied {
        record Approved(Map<String, Object> modifiedArguments) implements Decision {
            public Approved {
                modifiedArguments = modifiedArguments == null ? null : JsonCodec.immutableMap(modifiedArguments);
            }
        }

        record Denied(String reason, boolean terminate) implements Decision {}

        static Decision approved() {
            return new Approved(null);
        }

        static Decision approvedWithArguments(Object args) {
            return new Approved(JsonCodec.toMap(Objects.requireNonNull(args)));
        }

        static Decision denied(String reason) {
            return new Denied(reason == null || reason.isBlank() ? "Denied" : reason, false);
        }

        static Decision deniedAndTerminate(String reason) {
            return new Denied(reason == null || reason.isBlank() ? "Denied" : reason, true);
        }
    }

    private final Predicate<ToolCall> predicate;
    private final Handler handler;
    private final boolean durable;

    private Approval(Predicate<ToolCall> predicate, Handler handler, boolean durable) {
        this.predicate = predicate;
        this.handler = handler;
        this.durable = durable;
    }

    public static Builder builder(Handler handler) {
        return new Builder(handler);
    }

    /** Durable approval gate: matching tools return {@link ToolResult#suspended} instead of blocking. */
    public static Builder durable() {
        return new Builder(null).durable();
    }

    public static Handler viaSignalBus(SignalBus bus, Consumer<Request> onPending, Duration timeout) {
        Objects.requireNonNull(bus);
        Objects.requireNonNull(onPending);
        return (req, cancel) -> {
            onPending.accept(req);
            return bus.await(SIGNAL, req.requestId(), timeout, cancel)
                    .orElseGet(() -> Decision.denied("Approval timed out for tool \"" + req.toolName() + "\""));
        };
    }

    public static SignalBus.DeliveryStatus decide(SignalBus bus, String requestId, Decision decision) {
        return bus.deliver(SIGNAL, requestId, decision);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        Approval.Decision resumed = call.resumedDecision();
        if (resumed != null) {
            return switch (resumed) {
                case Decision.Approved a ->
                    next.proceed(a.modifiedArguments() != null ? call.withArguments(a.modifiedArguments()) : call);
                case Decision.Denied d ->
                    ToolResult.error(d.reason())
                            .withEffect(
                                    d.terminate() ? new ToolResult.Effect.Terminate() : new ToolResult.Effect.None());
            };
        }
        if (!predicate.test(call)) return next.proceed(call);
        if (durable) {
            return ToolResult.suspended(
                    "Approval required for tool \"" + call.toolCall().name() + "\"",
                    Map.of(
                            "toolCallId", call.toolCall().id(),
                            "tool", call.toolCall().name(),
                            "reason", "approval"));
        }
        call.cancellation().throwIfCancelled();
        AgentTool.Annotations annotations =
                call.tool() != null ? call.tool().metadata().annotations() : AgentTool.Annotations.DEFAULT;
        Request req = new Request(
                UUID.randomUUID().toString(),
                call.sessionId(),
                call.toolCall().id(),
                call.parentToolCallId(),
                call.toolCall().name(),
                call.arguments(),
                annotations);
        Decision decision = handler.review(req, call.cancellation());
        if (decision == null) return ToolResult.error("No approval decision returned");
        return switch (decision) {
            case Decision.Approved a ->
                next.proceed(a.modifiedArguments() != null ? call.withArguments(a.modifiedArguments()) : call);
            case Decision.Denied d ->
                ToolResult.error(d.reason())
                        .withEffect(d.terminate() ? new ToolResult.Effect.Terminate() : new ToolResult.Effect.None());
        };
    }

    public static final class Builder {
        private final Handler handler;
        private Predicate<ToolCall> predicate;
        private boolean durable;

        private Builder(Handler handler) {
            this.handler = handler;
        }

        private Builder combine(Predicate<ToolCall> next) {
            this.predicate = this.predicate == null ? next : this.predicate.and(next);
            return this;
        }

        /** Switches this gate to durable suspend mode; {@code handler} is then unused. */
        public Builder durable() {
            this.durable = true;
            return this;
        }

        public Builder forTools(String... names) {
            Set<String> set = Set.of(names);
            return combine(c -> set.contains(c.toolCall().name()));
        }

        /** Requires approval for tools annotated as destructive (and not read-only). */
        public Builder forDestructive() {
            return combine(c -> c.tool() != null
                    && c.tool().metadata().annotations().destructive()
                    && !c.tool().metadata().annotations().readOnly());
        }

        /** Requires approval for all tools except those annotated as read-only. */
        public Builder skipReadOnly() {
            return combine(
                    c -> c.tool() == null || !c.tool().metadata().annotations().readOnly());
        }

        public Builder when(Predicate<ToolCall> p) {
            return combine(Objects.requireNonNull(p));
        }

        public Approval build() {
            if (!durable) Objects.requireNonNull(handler, "handler");
            return new Approval(predicate == null ? c -> true : predicate, handler, durable);
        }
    }
}
