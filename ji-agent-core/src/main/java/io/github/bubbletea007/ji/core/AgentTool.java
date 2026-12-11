package io.github.bubbletea007.ji.core;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.ToolDefinition;

/**
 * Strongly-typed executable tool registered on an {@link Agent}.
 *
 * <p>Kept as an interface so Spring services and custom classes can implement it directly with
 * constructor injection and AOP proxies; for concise lambda-based tools use {@link #of} or {@link #ofMap}.
 */
public interface AgentTool<I> {

    /** Controls how the model and nested tool callers can reach a registered tool. */
    enum Exposure {
        DIRECT,
        MODEL_ONLY,
        DEFERRED,
        HIDDEN;

        public boolean isModelVisible() {
            return this == DIRECT || this == MODEL_ONLY;
        }

        public boolean isNestedCallable() {
            return this == DIRECT || this == DEFERRED;
        }
    }

    /** MCP/Pi-aligned behavioral hints used by declarative approval and safety policies. */
    record Annotations(boolean readOnly, boolean destructive, boolean idempotent, boolean openWorld) {
        public static final Annotations DEFAULT = new Annotations(false, false, false, false);
        public static final Annotations READ_ONLY = new Annotations(true, false, true, false);
        public static final Annotations DESTRUCTIVE = new Annotations(false, true, false, false);
    }

    /** Local runtime execution trust policy decoupled from untrusted {@link Annotations} hints. */
    record ExecutionPolicy(boolean eagerEligible, boolean cacheable, boolean parallelGuardExempt) {
        public static final ExecutionPolicy CONSERVATIVE = new ExecutionPolicy(false, false, false);

        public static ExecutionPolicy fromAnnotations(Annotations annotations) {
            Annotations a = annotations == null ? Annotations.DEFAULT : annotations;
            return new ExecutionPolicy(a.readOnly() && a.idempotent(), a.readOnly(), a.readOnly());
        }
    }

    /** Aggregated tool metadata (annotations, execution policy, exposure, prompt guidelines). */
    record Metadata(
            Annotations annotations,
            ExecutionPolicy executionPolicy,
            Exposure exposure,
            List<String> promptGuidelines) {
        public static final Metadata DEFAULT =
                new Metadata(Annotations.DEFAULT, ExecutionPolicy.CONSERVATIVE, Exposure.DIRECT, List.of());

        public Metadata {
            annotations = annotations == null ? Annotations.DEFAULT : annotations;
            executionPolicy = executionPolicy == null ? ExecutionPolicy.fromAnnotations(annotations) : executionPolicy;
            exposure = exposure == null ? Exposure.DIRECT : exposure;
            promptGuidelines = promptGuidelines == null ? List.of() : List.copyOf(promptGuidelines);
        }

        public Metadata(Annotations annotations, Exposure exposure, List<String> promptGuidelines) {
            this(annotations, ExecutionPolicy.fromAnnotations(annotations), exposure, promptGuidelines);
        }
    }

    /** Invokes another registered tool through the agent's validation, interceptor, and event pipeline. */
    @FunctionalInterface
    interface ToolCaller {
        ToolResult call(String toolName, Map<String, Object> arguments);
    }

    /** Immutable execution context injected into {@link AgentTool} invocations. */
    final class Context {
        private final String sessionId;
        private final String toolCallId;
        private final String parentToolCallId;
        private final String toolName;
        private final CancellationToken cancellation;
        private final SignalBus signals;
        private final RunContext runContext;
        private final Consumer<ToolResult> progressSink;
        private final ToolCaller toolCaller;

        Context(
                String sessionId,
                String toolCallId,
                String parentToolCallId,
                String toolName,
                CancellationToken cancellation,
                SignalBus signals,
                RunContext runContext,
                Consumer<ToolResult> progressSink,
                ToolCaller toolCaller) {
            this.sessionId = sessionId;
            this.toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            this.parentToolCallId = parentToolCallId;
            this.toolName = Objects.requireNonNull(toolName, "toolName");
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.signals = signals;
            this.runContext = runContext == null ? new RunContext() : runContext;
            this.progressSink = progressSink;
            this.toolCaller = toolCaller;
        }

        public static Context of(String toolCallId, String toolName) {
            return builder(toolCallId, toolName).build();
        }

        public static Builder builder(String toolCallId, String toolName) {
            return new Builder(toolCallId, toolName);
        }

        public String sessionId() {
            return sessionId;
        }

        public String toolCallId() {
            return toolCallId;
        }

        public String parentToolCallId() {
            return parentToolCallId;
        }

        public String toolName() {
            return toolName;
        }

        public CancellationToken cancellation() {
            return cancellation;
        }

        public SignalBus signals() {
            return signals;
        }

        public RunContext runContext() {
            return runContext;
        }

        public Consumer<ToolResult> progressSink() {
            return progressSink;
        }

        public ToolCaller toolCaller() {
            return toolCaller;
        }

        public void emitProgress(ToolResult update) {
            if (progressSink != null && update != null) progressSink.accept(update);
        }

        public void emitProgress(String text) {
            emitProgress(ToolResult.text(text));
        }

        /** Calls another tool registered in the current turn with {@code parentToolCallId = this.toolCallId}. */
        public ToolResult callTool(String name, Map<String, Object> arguments) {
            if (toolCaller == null) return ToolResult.error("Nested tool calls are not available in this context");
            return toolCaller.call(Objects.requireNonNull(name, "name"), arguments == null ? Map.of() : arguments);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Context other)) return false;
            return Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(toolCallId, other.toolCallId)
                    && Objects.equals(parentToolCallId, other.parentToolCallId)
                    && Objects.equals(toolName, other.toolName)
                    && Objects.equals(cancellation, other.cancellation)
                    && Objects.equals(signals, other.signals)
                    && Objects.equals(runContext, other.runContext)
                    && Objects.equals(progressSink, other.progressSink)
                    && Objects.equals(toolCaller, other.toolCaller);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    sessionId,
                    toolCallId,
                    parentToolCallId,
                    toolName,
                    cancellation,
                    signals,
                    runContext,
                    progressSink,
                    toolCaller);
        }

        @Override
        public String toString() {
            return "AgentTool.Context[sessionId=" + sessionId + ", toolCallId=" + toolCallId + ", toolName=" + toolName
                    + "]";
        }

        public static final class Builder {
            private final String toolCallId;
            private final String toolName;
            private String sessionId;
            private String parentToolCallId;
            private CancellationToken cancellation;
            private SignalBus signals;
            private RunContext runContext;
            private Consumer<ToolResult> progressSink;
            private ToolCaller toolCaller;

            private Builder(String toolCallId, String toolName) {
                this.toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
                this.toolName = Objects.requireNonNull(toolName, "toolName");
            }

            public Builder sessionId(String value) {
                this.sessionId = value;
                return this;
            }

            public Builder parentToolCallId(String value) {
                this.parentToolCallId = value;
                return this;
            }

            public Builder cancellation(CancellationToken value) {
                this.cancellation = value;
                return this;
            }

            public Builder signals(SignalBus value) {
                this.signals = value;
                return this;
            }

            public Builder runContext(RunContext value) {
                this.runContext = value;
                return this;
            }

            public Builder progressSink(Consumer<ToolResult> value) {
                this.progressSink = value;
                return this;
            }

            public Builder toolCaller(ToolCaller value) {
                this.toolCaller = value;
                return this;
            }

            public Context build() {
                return new Context(
                        sessionId,
                        toolCallId,
                        parentToolCallId,
                        toolName,
                        cancellation,
                        signals,
                        runContext,
                        progressSink,
                        toolCaller);
            }
        }
    }

    @FunctionalInterface
    interface Handler<I> {
        ToolResult execute(I input, Context context) throws Exception;
    }

    String name();

    String description();

    Schema parameters();

    default boolean strict() {
        return true;
    }

    default Agent.ToolExecutionMode executionMode() {
        return null;
    }

    default Metadata metadata() {
        return Metadata.DEFAULT;
    }

    default Map<String, Object> prepareArguments(Map<String, Object> rawArguments) {
        return rawArguments;
    }

    I decodeInput(Map<String, Object> arguments);

    ToolResult execute(I input, Context context) throws Exception;

    default ToolDefinition declaration() {
        return ToolDefinition.of(name(), description(), parameters(), strict());
    }

    default AgentTool<I> withMetadata(Metadata updated) {
        return DefaultTool.copy(this, strict(), executionMode(), updated);
    }

    default AgentTool<I> withExecutionMode(Agent.ToolExecutionMode mode) {
        return DefaultTool.copy(this, strict(), mode, metadata());
    }

    default AgentTool<I> withStrict(boolean value) {
        return DefaultTool.copy(this, value, executionMode(), metadata());
    }

    default AgentTool<I> sequential() {
        return withExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL);
    }

    default AgentTool<I> readOnly() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        Annotations updated = new Annotations(true, false, true, a.openWorld());
        return withMetadata(new Metadata(
                updated, ExecutionPolicy.fromAnnotations(updated), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> destructive() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        Annotations updated = new Annotations(false, true, a.idempotent(), a.openWorld());
        return withMetadata(new Metadata(
                updated, ExecutionPolicy.fromAnnotations(updated), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> withExecutionPolicy(ExecutionPolicy policy) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(
                cur.annotations(), Objects.requireNonNull(policy, "policy"), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> withExposure(Exposure exposure) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(cur.annotations(), cur.executionPolicy(), exposure, cur.promptGuidelines()));
    }

    default AgentTool<I> withGuidelines(String... guidelines) {
        Metadata cur = metadata();
        return withMetadata(
                new Metadata(cur.annotations(), cur.executionPolicy(), cur.exposure(), List.of(guidelines)));
    }

    static List<ToolDefinition> declarations(Collection<? extends AgentTool<?>> tools) {
        return tools.stream()
                .filter(t -> t.metadata().exposure() != Exposure.HIDDEN)
                .map(AgentTool::declaration)
                .toList();
    }

    /**
     * Reflection-free typed tool factory pairing an explicit {@link Schema} with an explicit input
     * decoder (ideal for GraalVM Native Image and zero-reflection tools).
     */
    static <I> AgentTool<I> of(
            String name,
            String description,
            Schema parameters,
            Function<Map<String, Object>, I> decoder,
            Handler<I> handler) {
        return new DefaultTool<>(
                Objects.requireNonNull(name, "name"),
                description == null ? "" : description,
                Objects.requireNonNull(parameters, "parameters"),
                true,
                null,
                Metadata.DEFAULT,
                Objects.requireNonNull(decoder, "decoder"),
                Objects.requireNonNull(handler, "handler"),
                Function.identity());
    }

    /** Convenience typed tool factory deriving {@link Schema} and input decoding from {@code inputType} via reflection. */
    static <I> AgentTool<I> of(String name, String description, Class<I> inputType, Handler<I> handler) {
        Objects.requireNonNull(inputType, "inputType");
        return of(
                name,
                description,
                Schema.fromType(inputType),
                args -> JsonCodec.convert(args == null ? Map.of() : args, inputType),
                handler);
    }

    static AgentTool<Map<String, Object>> ofMap(
            String name, String description, Schema parameters, Handler<Map<String, Object>> handler) {
        return ofMap(name, description, parameters, true, handler);
    }

    static AgentTool<Map<String, Object>> ofMap(
            String name, String description, Schema parameters, boolean strict, Handler<Map<String, Object>> handler) {
        return new DefaultTool<>(
                Objects.requireNonNull(name, "name"),
                description == null ? "" : description,
                Objects.requireNonNull(parameters, "parameters"),
                strict,
                null,
                Metadata.DEFAULT,
                args -> args == null ? Map.of() : args,
                Objects.requireNonNull(handler, "handler"),
                Function.identity());
    }
}

record DefaultTool<I>(
        String name,
        String description,
        Schema parameters,
        boolean strict,
        Agent.ToolExecutionMode executionMode,
        AgentTool.Metadata metadata,
        Function<Map<String, Object>, I> decoder,
        AgentTool.Handler<I> handler,
        Function<Map<String, Object>, Map<String, Object>> preparer)
        implements AgentTool<I> {

    DefaultTool {
        metadata = metadata == null ? Metadata.DEFAULT : metadata;
    }

    static <I> AgentTool<I> copy(
            AgentTool<I> base, boolean strict, Agent.ToolExecutionMode mode, AgentTool.Metadata meta) {
        if (base instanceof DefaultTool<I> d) {
            return new DefaultTool<>(
                    d.name, d.description, d.parameters, strict, mode, meta, d.decoder, d.handler, d.preparer);
        }
        return new DefaultTool<>(
                base.name(),
                base.description(),
                base.parameters(),
                strict,
                mode,
                meta,
                base::decodeInput,
                base::execute,
                base::prepareArguments);
    }

    @Override
    public Map<String, Object> prepareArguments(Map<String, Object> rawArguments) {
        return preparer.apply(rawArguments);
    }

    @Override
    public I decodeInput(Map<String, Object> arguments) {
        return decoder.apply(arguments);
    }

    @Override
    public ToolResult execute(I input, Context context) throws Exception {
        return handler.execute(input, context);
    }
}
