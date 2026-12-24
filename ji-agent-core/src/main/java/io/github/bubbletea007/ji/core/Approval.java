package io.github.bubbletea007.ji.core;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.JsonCodec;

/**
 * Human-in-the-loop tool approval {@link AgentInterceptor} supporting synchronous blocking
 * {@link Handler}s and durable suspend/resume ({@link #durable()}).
 *
 * <p>For in-process async signal-bus rendezvous, use
 * {@code io.github.bubbletea007.ji.middleware.SignalBus#approvalHandler}.
 */
public final class Approval implements AgentInterceptor {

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

    public sealed interface Decision permits Decision.Approved, Decision.Denied {
        record Approved(Map<String, Object> modifiedArguments) implements Decision {
            public Approved {
                modifiedArguments = modifiedArguments == null ? null : JsonCodec.immutableMap(modifiedArguments);
            }
        }

        record Denied(String reason, boolean terminate) implements Decision {
            public Denied {
                reason = (reason == null || reason.isBlank()) ? "Tool execution denied." : reason;
            }
        }

        static Decision approved() {
            return new Approved(null);
        }

        static Decision approved(Map<String, Object> modifiedArguments) {
            return new Approved(modifiedArguments);
        }

        static Decision approvedWithArguments(Map<String, ?> modifiedArguments) {
            if (modifiedArguments == null) return new Approved(null);
            Map<String, Object> copy = new java.util.LinkedHashMap<>(modifiedArguments.size());
            copy.putAll(modifiedArguments);
            return new Approved(copy);
        }

        static Decision denied(String reason) {
            return new Denied(reason, false);
        }

        static Decision deniedAndTerminate(String reason) {
            return new Denied(reason, true);
        }
    }

    @FunctionalInterface
    public interface Handler {
        Decision review(Request request, CancellationToken cancellation);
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

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        if (call.tool() != null && call.tool().isSynthetic()) {
            return next.proceed(call);
        }
        if (call.resumedDecision().isPresent()) {
            Approval.Decision resumed = call.resumedDecision().get();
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

        public Builder forAllTools() {
            return combine(c -> true);
        }

        public Builder forTools(String... names) {
            Set<String> set = Set.of(names);
            return combine(c -> set.contains(c.toolCall().name()));
        }

        public Builder forDestructive() {
            return combine(
                    c -> c.tool() != null && c.tool().metadata().annotations().destructive());
        }

        public Builder skipReadOnly() {
            return combine(
                    c -> c.tool() == null || !c.tool().metadata().annotations().readOnly());
        }

        public Builder forOpenWorld() {
            return combine(
                    c -> c.tool() != null && c.tool().metadata().annotations().openWorld());
        }

        public Builder when(Predicate<ToolCall> custom) {
            return combine(Objects.requireNonNull(custom, "custom"));
        }

        public Approval build() {
            if (!durable && handler == null) {
                throw new IllegalStateException("Non-durable Approval requires a Handler");
            }
            return new Approval(predicate == null ? c -> true : predicate, handler, durable);
        }
    }
}
