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

    /** Per-tool scheduling policy, independent of the agent-wide {@link Agent.ToolExecutionMode}. */
    enum ToolConcurrency {
        /** Derives sequential execution from {@link Annotations#destructive()} when unset. */
        AUTO,
        /** Explicitly permits parallel execution, even for a destructive tool. */
        PARALLEL,
        /** Forces sequential execution. */
        SEQUENTIAL
    }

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

        /**
         * Conservative defaults for annotations received from an untrusted remote source. These
         * match the MCP specification defaults: not read-only, destructive, not idempotent, and
         * open-world. In particular, {@link #DEFAULT} is <em>not</em> safe for untrusted tools
         * because its {@code destructive=false} would bypass {@code Approval.forDestructive()}.
         */
        public static final Annotations UNTRUSTED = new Annotations(false, true, false, true);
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

        /** Calls another registered tool with an additional nested cancellation scope. */
        default ToolResult call(String toolName, Map<String, Object> arguments, CancellationToken cancellation) {
            if (cancellation != null) cancellation.throwIfCancelled();
            return call(toolName, arguments);
        }
    }

    /** Immutable execution context injected into {@link AgentTool} invocations. */
    final class Context {
        private final String sessionId;
        private final String toolCallId;
        private final String parentToolCallId;
        private final String toolName;
        private final CancellationToken cancellation;
        private final RunContext runContext;
        private final UsageReporter usageReporter;
        private final Consumer<ToolResult> progressSink;
        private final ToolCaller toolCaller;

        Context(
                String sessionId,
                String toolCallId,
                String parentToolCallId,
                String toolName,
                CancellationToken cancellation,
                RunContext runContext,
                UsageReporter usageReporter,
                Consumer<ToolResult> progressSink,
                ToolCaller toolCaller) {
            this.sessionId = sessionId;
            this.toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            this.parentToolCallId = parentToolCallId;
            this.toolName = Objects.requireNonNull(toolName, "toolName");
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            this.runContext = runContext == null ? new RunContext() : runContext;
            this.usageReporter = usageReporter;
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

        public RunContext runContext() {
            return runContext;
        }

        /**
         * Reports usage into the current run's accounting. Sources are relative to the current run
         * (for example {@code tool:<name>}); nested prefixes are applied by the core. The returned
         * reporter is thread-safe and may be invoked from background threads; reports arriving after
         * the run has settled are ignored. When no run is attached this returns
         * {@link UsageReporter#NOOP}.
         */
        public UsageReporter usageReporter() {
            return usageReporter == null ? UsageReporter.NOOP : usageReporter;
        }

        boolean hasUsageReporter() {
            return usageReporter != null;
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
            return callTool(name, arguments, null);
        }

        /**
         * Calls another tool registered in the current turn under an additional cancellation scope
         * (for example, a sandbox or per-call timeout) linked to this context's cancellation token.
         */
        public ToolResult callTool(String name, Map<String, Object> arguments, CancellationToken cancellation) {
            if (toolCaller == null) return ToolResult.error("Nested tool calls are not available in this context");
            Objects.requireNonNull(name, "name");
            Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
            return cancellation == null
                    ? toolCaller.call(name, safeArgs)
                    : toolCaller.call(name, safeArgs, cancellation);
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
            private RunContext runContext;
            private UsageReporter usageReporter;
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

            public Builder runContext(RunContext value) {
                this.runContext = value;
                return this;
            }

            public Builder usageReporter(UsageReporter value) {
                this.usageReporter = value;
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
                        runContext,
                        usageReporter,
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

    /** True for internal SDK-synthesized control tools (such as structured-output submission). */
    default boolean isSynthetic() {
        return false;
    }

    default ToolConcurrency concurrency() {
        return ToolConcurrency.AUTO;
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
        return DefaultTool.copy(this, strict(), concurrency(), updated);
    }

    default AgentTool<I> withConcurrency(ToolConcurrency concurrency) {
        return DefaultTool.copy(this, strict(), Objects.requireNonNull(concurrency, "concurrency"), metadata());
    }

    default AgentTool<I> withStrict(boolean value) {
        return DefaultTool.copy(this, value, concurrency(), metadata());
    }

    default AgentTool<I> sequential() {
        return withConcurrency(ToolConcurrency.SEQUENTIAL);
    }

    default AgentTool<I> parallel() {
        return withConcurrency(ToolConcurrency.PARALLEL);
    }

    default AgentTool<I> idempotent() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        Annotations updated = new Annotations(a.readOnly(), a.destructive(), true, a.openWorld());
        return withMetadata(new Metadata(updated, cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> deferred() {
        return withExposure(Exposure.DEFERRED);
    }

    default AgentTool<I> readOnly() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        Annotations updated = new Annotations(true, false, true, a.openWorld());
        return withMetadata(new Metadata(updated, cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> destructive() {
        Metadata cur = metadata();
        Annotations a = cur.annotations();
        Annotations updated = new Annotations(false, true, a.idempotent(), a.openWorld());
        return withMetadata(new Metadata(updated, cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> withAnnotations(Annotations annotations) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(
                Objects.requireNonNull(annotations, "annotations"), cur.exposure(), cur.promptGuidelines()));
    }

    default AgentTool<I> withExposure(Exposure exposure) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(cur.annotations(), exposure, cur.promptGuidelines()));
    }

    default AgentTool<I> withGuidelines(String... guidelines) {
        Metadata cur = metadata();
        return withMetadata(new Metadata(cur.annotations(), cur.exposure(), List.of(guidelines)));
    }

    /**
     * Builds model tool declarations from an already-filtered visible tool set. Only HIDDEN is
     * excluded defensively; exposure/filter projection (including explicit DEFERRED activation) is
     * owned by {@link ToolCatalog}.
     */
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
                ToolConcurrency.AUTO,
                Metadata.DEFAULT,
                Objects.requireNonNull(decoder, "decoder"),
                Objects.requireNonNull(handler, "handler"),
                Function.identity());
    }

    /** Zero-argument tool factory for tools requiring no input parameters. */
    static AgentTool<Void> of(String name, String description, java.util.function.Supplier<ToolResult> handler) {
        Objects.requireNonNull(handler, "handler");
        return of(name, description, Schema.emptyObject(), ignored -> null, (ignored, ctx) -> handler.get());
    }

    /** Context-free typed tool factory deriving {@link Schema} and decoding from {@code inputType}. */
    static <I> AgentTool<I> of(String name, String description, Class<I> inputType, Function<I, ToolResult> handler) {
        Objects.requireNonNull(handler, "handler");
        return of(name, description, inputType, (input, ctx) -> handler.apply(input));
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
                ToolConcurrency.AUTO,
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
        boolean synthetic,
        AgentTool.ToolConcurrency concurrency,
        AgentTool.Metadata metadata,
        Function<Map<String, Object>, I> decoder,
        AgentTool.Handler<I> handler,
        Function<Map<String, Object>, Map<String, Object>> preparer)
        implements AgentTool<I> {

    DefaultTool(
            String name,
            String description,
            Schema parameters,
            boolean strict,
            AgentTool.ToolConcurrency concurrency,
            AgentTool.Metadata metadata,
            Function<Map<String, Object>, I> decoder,
            AgentTool.Handler<I> handler,
            Function<Map<String, Object>, Map<String, Object>> preparer) {
        this(name, description, parameters, strict, false, concurrency, metadata, decoder, handler, preparer);
    }

    DefaultTool {
        metadata = metadata == null ? Metadata.DEFAULT : metadata;
    }

    static <I> AgentTool<I> copy(
            AgentTool<I> base, boolean strict, AgentTool.ToolConcurrency concurrency, AgentTool.Metadata meta) {
        if (base instanceof DefaultTool<I> d) {
            return new DefaultTool<>(
                    d.name,
                    d.description,
                    d.parameters,
                    strict,
                    d.synthetic,
                    concurrency,
                    meta,
                    d.decoder,
                    d.handler,
                    d.preparer);
        }
        return new DefaultTool<>(
                base.name(),
                base.description(),
                base.parameters(),
                strict,
                base.isSynthetic(),
                concurrency,
                meta,
                base::decodeInput,
                base::execute,
                base::prepareArguments);
    }

    @Override
    public boolean isSynthetic() {
        return synthetic;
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
