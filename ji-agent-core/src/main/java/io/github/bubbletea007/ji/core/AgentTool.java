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
        /** Declared to the model when active and callable from nested {@code ctx.callTool(...)}. */
        DIRECT,
        /** Declared to the model when active, never callable from nested {@code ctx.callTool(...)}. */
        MODEL_ONLY,
        /** Registered and callable via {@code ctx.callTool(...)}, omitted from model declarations unless activated. */
        DEFERRED,
        /** Registered but neither declared to the model nor callable. */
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

    /** Aggregated tool metadata (annotations, exposure, prompt guidelines). */
    record Metadata(Annotations annotations, Exposure exposure, List<String> promptGuidelines) {
        public static final Metadata DEFAULT = new Metadata(Annotations.DEFAULT, Exposure.DIRECT, List.of());

        public Metadata {
            annotations = annotations == null ? Annotations.DEFAULT : annotations;
            exposure = exposure == null ? Exposure.DIRECT : exposure;
            promptGuidelines = promptGuidelines == null ? List.of() : List.copyOf(promptGuidelines);
        }
    }

    /** Invokes another registered tool through the agent's validation, interceptor, and event pipeline. */
    @FunctionalInterface
    interface ToolCaller {
        ToolResult call(String toolName, Map<String, Object> arguments);
    }

    /** Immutable execution context injected into {@link AgentTool} invocations. */
    record Context(
            String sessionId,
            String toolCallId,
            String parentToolCallId,
            String toolName,
            CancellationToken cancellation,
            SignalBus signals,
            Consumer<ToolResult> progressSink,
            ToolCaller toolCaller) {

        public Context {
            Objects.requireNonNull(toolCallId, "toolCallId");
            Objects.requireNonNull(toolName, "toolName");
            cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        }

        public Context(
                String sessionId,
                String toolCallId,
                String parentToolCallId,
                String toolName,
                CancellationToken cancellation,
                SignalBus signals,
                Consumer<ToolResult> progressSink) {
            this(sessionId, toolCallId, parentToolCallId, toolName, cancellation, signals, progressSink, null);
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

    /** Optional hook normalizing raw tool-call arguments prior to schema validation and interception. */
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

    default AgentTool<I> strict(boolean value) {
        return DefaultTool.copy(this, value, executionMode(), metadata());
    }

    default AgentTool<I> sequential() {
        return withExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL);
    }

    default AgentTool<I> readOnly() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        return withMetadata(new Metadata(
                new Annotations(true, false, true, a.openWorld()), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> destructive() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        return withMetadata(new Metadata(
                new Annotations(false, true, a.idempotent(), a.openWorld()), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> exposure(Exposure exposure) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(cur.annotations(), exposure, cur.promptGuidelines()));
    }

    default AgentTool<I> guidelines(String... guidelines) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(cur.annotations(), cur.exposure(), List.of(guidelines)));
    }

    static List<ToolDefinition> declarations(Collection<? extends AgentTool<?>> tools) {
        return tools.stream()
                .filter(t -> t.metadata().exposure() != Exposure.HIDDEN)
                .map(AgentTool::declaration)
                .toList();
    }

    static <I> AgentTool<I> of(String name, String description, Class<I> inputType, Handler<I> handler) {
        Objects.requireNonNull(inputType, "inputType");
        return new DefaultTool<>(
                Objects.requireNonNull(name, "name"),
                description == null ? "" : description,
                Schema.fromType(inputType),
                true,
                null,
                Metadata.DEFAULT,
                args -> JsonCodec.convert(args == null ? Map.of() : args, inputType),
                Objects.requireNonNull(handler, "handler"),
                Function.identity());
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
