package io.github.bubbletea007.ji.codemode;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;

/**
 * Isolated JavaScript execution sandbox for programmatic tool calling.
 *
 * <p>Executes model-authored ES2024 scripts with zero host filesystem, network, process, thread, or
 * reflection access. The script's sole external capability is invoking the injected {@link ToolSpec}
 * functions (supporting concurrent {@code Promise.all} on Java 21 Virtual Threads), emitting text or
 * base64 image outputs, and reading/writing bounded JSON state via {@code store()}/{@code load()}.
 *
 * <p>All third-party sandbox engine types are hidden behind a package-private runtime boundary.
 */
public final class CodeSandbox implements AutoCloseable {

    /** Tool bridge invoked by scripts via {@code await tools.<name>(args)}. */
    @FunctionalInterface
    public interface ToolHandler {
        Object execute(Map<String, Object> arguments, CancellationToken cancel) throws Exception;
    }

    /** Descriptor and execution callback for one tool exposed inside a sandbox script. */
    public record ToolSpec(String name, String description, Schema parameters, ToolHandler handler) {
        public ToolSpec {
            name = Objects.requireNonNull(name, "name").trim();
            if (name.isEmpty()) throw new IllegalArgumentException("ToolSpec name must not be blank");
            description = description == null ? "" : description.trim();
            parameters = parameters == null ? Schema.object().build() : parameters;
            handler = Objects.requireNonNull(handler, "handler");
        }
    }

    /** Resource and safety bounds enforced on every script execution. */
    public record Limits(
            Duration timeout,
            long maxStatements,
            int maxToolCalls,
            int maxConcurrentToolCalls,
            int maxOutputChars,
            int maxOutputItems,
            int maxStoreValueChars,
            int maxStoreTotalChars) {

        public static final Limits DEFAULT =
                new Limits(Duration.ofSeconds(30), 1_000_000L, 64, 8, 64 * 1024, 1_000, 128 * 1024, 512 * 1024);

        public Limits {
            if (timeout != null && timeout.isNegative()) {
                throw new IllegalArgumentException("timeout must not be negative");
            }
            if (maxStatements < 1) throw new IllegalArgumentException("maxStatements must be >= 1");
            if (maxToolCalls < 0) throw new IllegalArgumentException("maxToolCalls must be >= 0");
            if (maxConcurrentToolCalls < 1) {
                throw new IllegalArgumentException("maxConcurrentToolCalls must be >= 1");
            }
            if (maxOutputChars < 256) throw new IllegalArgumentException("maxOutputChars must be >= 256");
            if (maxOutputItems < 1) throw new IllegalArgumentException("maxOutputItems must be >= 1");
            if (maxStoreValueChars < 256) throw new IllegalArgumentException("maxStoreValueChars must be >= 256");
            if (maxStoreTotalChars < maxStoreValueChars) {
                throw new IllegalArgumentException("maxStoreTotalChars must be >= maxStoreValueChars");
            }
        }

        public Limits withTimeout(Duration value) {
            return new Limits(
                    value,
                    maxStatements,
                    maxToolCalls,
                    maxConcurrentToolCalls,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }

        public Limits withMaxStatements(long value) {
            return new Limits(
                    timeout,
                    value,
                    maxToolCalls,
                    maxConcurrentToolCalls,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }

        public Limits withMaxToolCalls(int value) {
            return new Limits(
                    timeout,
                    maxStatements,
                    value,
                    maxConcurrentToolCalls,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }

        public Limits withMaxConcurrentToolCalls(int value) {
            return new Limits(
                    timeout,
                    maxStatements,
                    maxToolCalls,
                    value,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }

        public Limits withMaxOutputChars(int value) {
            return new Limits(
                    timeout,
                    maxStatements,
                    maxToolCalls,
                    maxConcurrentToolCalls,
                    value,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }
    }

    /** Output emitted by a script via {@code text()}, {@code console.*}, or {@code image()}. */
    public sealed interface OutputItem permits OutputItem.Text, OutputItem.Image {
        record Text(String text, boolean console) implements OutputItem {
            public Text {
                text = text == null ? "" : text;
            }
        }

        record Image(String data, String mimeType) implements OutputItem {
            public Image {
                data = Objects.requireNonNull(data, "data");
                mimeType = Objects.requireNonNull(mimeType, "mimeType");
            }
        }
    }

    /** Audit record of one nested tool invocation issued during a script execution. */
    public record ToolInvocation(String toolName, Map<String, Object> arguments, boolean isError, long durationMs) {
        public ToolInvocation {
            toolName = Objects.requireNonNull(toolName, "toolName");
            arguments = JsonCodec.immutableMap(arguments);
        }
    }

    /** Atomic JSON store mutations produced by a successful script via {@code store(key, value)}. */
    public record StoreDelta(Map<String, Object> set, Set<String> deleted) {
        public static final StoreDelta EMPTY = new StoreDelta(Map.of(), Set.of());

        public StoreDelta {
            set = (set == null || set.isEmpty()) ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(set));
            deleted = (deleted == null || deleted.isEmpty()) ? Set.of() : Set.copyOf(deleted);
        }

        public boolean isEmpty() {
            return set.isEmpty() && deleted.isEmpty();
        }

        /** Applies this delta atomically to {@code target}. */
        public void applyTo(Map<String, Object> target) {
            Objects.requireNonNull(target, "target");
            for (String key : deleted) target.remove(key);
            target.putAll(set);
        }
    }

    /** Structured failure details returned when a script does not complete normally. */
    public record ErrorInfo(Kind kind, String name, String message, String stack) {
        public enum Kind {
            SYNTAX,
            RUNTIME,
            TIMEOUT,
            ABORTED,
            LIMIT_EXCEEDED,
            STALLED,
            SANDBOX
        }

        public ErrorInfo {
            kind = Objects.requireNonNull(kind, "kind");
            name = name == null ? kind.name() : name;
            message = message == null ? "" : message;
            stack = stack == null ? "" : stack;
        }
    }

    /** Complete outcome of a single sandbox script execution. */
    public record Result(
            boolean ok,
            Object returnValue,
            List<OutputItem> outputs,
            List<ToolInvocation> calls,
            StoreDelta storeDelta,
            ErrorInfo error,
            long durationMs) {
        public Result {
            outputs = outputs == null ? List.of() : List.copyOf(outputs);
            calls = calls == null ? List.of() : List.copyOf(calls);
            storeDelta = storeDelta == null ? StoreDelta.EMPTY : storeDelta;
        }
    }

    private final Limits limits;
    private final GraalJsRuntime runtime;

    private CodeSandbox(Limits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.runtime = new GraalJsRuntime();
    }

    /** Creates a new sandbox with {@link Limits#DEFAULT}. */
    public static CodeSandbox create() {
        return new CodeSandbox(Limits.DEFAULT);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Limits limits() {
        return limits;
    }

    public Result execute(String code, List<ToolSpec> tools) {
        return execute(code, tools, Map.of(), CancellationToken.none());
    }

    public Result execute(
            String code, List<ToolSpec> tools, Map<String, Object> storeSnapshot, CancellationToken cancel) {
        Objects.requireNonNull(code, "code");
        List<ToolSpec> safeTools = tools == null ? List.of() : List.copyOf(tools);
        Map<String, Object> safeStore = storeSnapshot == null ? Map.of() : storeSnapshot;
        CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
        return runtime.execute(code, safeTools, safeStore, limits, effectiveCancel);
    }

    @Override
    public void close() {
        runtime.close();
    }

    public static final class Builder {
        private Limits limits = Limits.DEFAULT;

        private Builder() {}

        public Builder limits(Limits value) {
            this.limits = Objects.requireNonNull(value, "limits");
            return this;
        }

        public Builder timeout(Duration value) {
            this.limits = this.limits.withTimeout(value);
            return this;
        }

        public Builder maxStatements(long value) {
            this.limits = this.limits.withMaxStatements(value);
            return this;
        }

        public Builder maxToolCalls(int value) {
            this.limits = this.limits.withMaxToolCalls(value);
            return this;
        }

        public Builder maxConcurrentToolCalls(int value) {
            this.limits = this.limits.withMaxConcurrentToolCalls(value);
            return this;
        }

        public Builder maxOutputChars(int value) {
            this.limits = this.limits.withMaxOutputChars(value);
            return this;
        }

        public CodeSandbox build() {
            return new CodeSandbox(limits);
        }
    }
}
