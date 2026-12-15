package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;

/**
 * First-class peer-to-peer multi-agent control transfer (Handoff), complementing subagent
 * delegation ({@link Agent#asTool}).
 *
 * <p>Declare handoff destinations as ordinary {@link AgentTool}s via {@link #to} or
 * {@link #builder}. Every {@link Agent}, {@link AgentSession}, {@link AgentStream}, and persistent
 * {@code SessionManager} handles {@link Transfer} natively within the unified turn loop—preserving
 * history, compaction, approval gates, streaming events ({@link AgentEvent.Handoff}), and sticky
 * specialist sessions without any separate runner wrapper.
 *
 * <p><strong>Event listener semantics:</strong> Per-agent listeners attached via
 * {@link Agent.Builder#onEvent} receive events only while that {@link Agent} is the active agent on
 * the session (after a handoff, {@link AgentEvent.Handoff} and subsequent turn/end events route to
 * the receiving specialist). To observe the complete multi-agent run lifecycle uninterrupted across
 * handoffs, attach listeners at the session or stream level ({@link AgentSession#subscribe} or
 * {@link AgentStream#onEvent}).
 */
public final class Handoff {
    public static final int DEFAULT_MAX_HANDOFFS = 10;
    private static final Schema INPUT_SCHEMA = Schema.object()
            .optional("reason", Schema.string("Optional brief reason or context summary for transferring control."))
            .build();

    private Handoff() {}

    /** Input schema exposed to the model on a handoff tool. */
    public record Input(
            @Description("Optional brief reason or context summary for transferring control.")
            Optional<String> reason) {
        public Input {
            reason = reason == null ? Optional.empty() : reason;
        }
    }

    /** Immutable handoff payload carried in {@link ToolResult.Effect.Handoff} when a handoff tool executes. */
    public record Transfer(
            Agent target, String toolName, String agentKey, String reason, UnaryOperator<List<Message>> inputFilter) {
        public Transfer(Agent target, String toolName, String reason, UnaryOperator<List<Message>> inputFilter) {
            this(target, toolName, toolName, reason, inputFilter);
        }

        public Transfer {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(toolName, "toolName");
            agentKey = (agentKey == null || agentKey.isBlank()) ? toolName : agentKey;
            reason = reason == null ? "" : reason;
        }
    }

    /** Creates a handoff tool transferring control to {@code target}. */
    public static AgentTool<Input> to(String toolName, String description, Agent target) {
        return builder(toolName, description, target).build();
    }

    /**
     * Creates a lazily resolved handoff tool, enabling cyclic handoff graphs (e.g. {@code A <-> B})
     * between immutable {@link Agent} instances.
     */
    public static AgentTool<Input> to(String toolName, String description, Supplier<Agent> targetSupplier) {
        return builder(toolName, description, targetSupplier).build();
    }

    public static ToolBuilder builder(String toolName, String description, Agent target) {
        Objects.requireNonNull(target, "target");
        return new ToolBuilder(toolName, description, () -> target);
    }

    public static ToolBuilder builder(String toolName, String description, Supplier<Agent> targetSupplier) {
        return new ToolBuilder(toolName, description, targetSupplier);
    }

    public static final class ToolBuilder {
        private final String toolName;
        private final String description;
        private final Supplier<Agent> targetSupplier;
        private String agentKey;
        private UnaryOperator<List<Message>> inputFilter;
        private BiConsumer<Transfer, AgentTool.Context> onHandoff;

        private ToolBuilder(String toolName, String description, Supplier<Agent> targetSupplier) {
            this.toolName = Objects.requireNonNull(toolName, "toolName");
            this.description = description == null ? "" : description;
            this.targetSupplier = Objects.requireNonNull(targetSupplier, "targetSupplier");
        }

        /**
         * Stable persistence key recorded in {@link SessionState#activeAgent()} for restoring the
         * specialist agent across process restarts (defaults to {@code toolName}).
         */
        public ToolBuilder agentKey(String key) {
            this.agentKey = key;
            return this;
        }

        /** Optional non-destructive filter transforming history visible to the receiving agent. */
        public ToolBuilder inputFilter(UnaryOperator<List<Message>> filter) {
            this.inputFilter = filter;
            return this;
        }

        /** Optional side-effect callback executed when the handoff tool is invoked. */
        public ToolBuilder onHandoff(BiConsumer<Transfer, AgentTool.Context> listener) {
            this.onHandoff = listener;
            return this;
        }

        public AgentTool<Input> build() {
            String key = (agentKey == null || agentKey.isBlank()) ? toolName : agentKey;
            UnaryOperator<List<Message>> filter = this.inputFilter;
            BiConsumer<Transfer, AgentTool.Context> listener = this.onHandoff;
            return AgentTool.of(
                            toolName,
                            description,
                            INPUT_SCHEMA,
                            args -> {
                                Object raw = args == null ? null : args.get("reason");
                                return new Input(raw instanceof String s ? Optional.of(s) : Optional.empty());
                            },
                            (input, ctx) -> {
                                Agent target = Objects.requireNonNull(
                                        targetSupplier.get(),
                                        "Handoff target supplier returned null for tool: " + toolName);
                                String reason = input != null
                                        ? input.reason().orElse("").trim()
                                        : "";
                                Transfer transfer = new Transfer(target, toolName, key, reason, filter);
                                if (listener != null) listener.accept(transfer, ctx);
                                String ack = reason.isEmpty()
                                        ? "Transferred control via " + toolName + "."
                                        : "Transferred control via " + toolName + ": " + reason;
                                return ToolResult.handoff(ack, transfer);
                            })
                    .sequential();
        }
    }
}
