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

    /** Immutable resource and safety bounds enforced on every script execution. */
    public static final class Limits {
        public static final Limits DEFAULT = builder().build();

        private final Duration timeout;
        private final long maxStatements;
        private final int maxToolCalls;
        private final int maxConcurrentToolCalls;
        private final int maxOutputChars;
        private final int maxOutputItems;
        private final int maxStoreValueChars;
        private final int maxStoreTotalChars;

        private Limits(Builder b) {
            if (b.timeout != null && b.timeout.isNegative()) {
                throw new IllegalArgumentException("timeout must not be negative");
            }
            if (b.maxStatements < 1) throw new IllegalArgumentException("maxStatements must be >= 1");
            if (b.maxToolCalls < 0) throw new IllegalArgumentException("maxToolCalls must be >= 0");
            if (b.maxConcurrentToolCalls < 1) {
                throw new IllegalArgumentException("maxConcurrentToolCalls must be >= 1");
            }
            if (b.maxOutputChars < 256) throw new IllegalArgumentException("maxOutputChars must be >= 256");
            if (b.maxOutputItems < 1) throw new IllegalArgumentException("maxOutputItems must be >= 1");
            if (b.maxStoreValueChars < 256) throw new IllegalArgumentException("maxStoreValueChars must be >= 256");
            if (b.maxStoreTotalChars < b.maxStoreValueChars) {
                throw new IllegalArgumentException("maxStoreTotalChars must be >= maxStoreValueChars");
            }
            this.timeout = b.timeout;
            this.maxStatements = b.maxStatements;
            this.maxToolCalls = b.maxToolCalls;
            this.maxConcurrentToolCalls = b.maxConcurrentToolCalls;
            this.maxOutputChars = b.maxOutputChars;
            this.maxOutputItems = b.maxOutputItems;
            this.maxStoreValueChars = b.maxStoreValueChars;
            this.maxStoreTotalChars = b.maxStoreTotalChars;
        }

        public static Builder builder() {
            return new Builder();
        }

        public Builder toBuilder() {
            return new Builder()
                    .timeout(timeout)
                    .maxStatements(maxStatements)
                    .maxToolCalls(maxToolCalls)
                    .maxConcurrentToolCalls(maxConcurrentToolCalls)
                    .maxOutputChars(maxOutputChars)
                    .maxOutputItems(maxOutputItems)
                    .maxStoreValueChars(maxStoreValueChars)
                    .maxStoreTotalChars(maxStoreTotalChars);
        }

        public Duration timeout() {
            return timeout;
        }

        public long maxStatements() {
            return maxStatements;
        }

        public int maxToolCalls() {
            return maxToolCalls;
        }

        public int maxConcurrentToolCalls() {
            return maxConcurrentToolCalls;
        }

        public int maxOutputChars() {
            return maxOutputChars;
        }

        public int maxOutputItems() {
            return maxOutputItems;
        }

        public int maxStoreValueChars() {
            return maxStoreValueChars;
        }

        public int maxStoreTotalChars() {
            return maxStoreTotalChars;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Limits other)) return false;
            return maxStatements == other.maxStatements
                    && maxToolCalls == other.maxToolCalls
                    && maxConcurrentToolCalls == other.maxConcurrentToolCalls
                    && maxOutputChars == other.maxOutputChars
                    && maxOutputItems == other.maxOutputItems
                    && maxStoreValueChars == other.maxStoreValueChars
                    && maxStoreTotalChars == other.maxStoreTotalChars
                    && Objects.equals(timeout, other.timeout);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    timeout,
                    maxStatements,
                    maxToolCalls,
                    maxConcurrentToolCalls,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars);
        }

        @Override
        public String toString() {
            return "Limits[timeout=" + timeout + ", maxStatements=" + maxStatements + ", maxToolCalls=" + maxToolCalls
                    + ", maxConcurrentToolCalls=" + maxConcurrentToolCalls + ", maxOutputChars=" + maxOutputChars
                    + ", maxOutputItems=" + maxOutputItems + ", maxStoreValueChars=" + maxStoreValueChars
                    + ", maxStoreTotalChars=" + maxStoreTotalChars + "]";
        }

        public static final class Builder {
            private Duration timeout = Duration.ofSeconds(30);
            private long maxStatements = 1_000_000L;
            private int maxToolCalls = 64;
            private int maxConcurrentToolCalls = 8;
            private int maxOutputChars = 64 * 1024;
            private int maxOutputItems = 1_000;
            private int maxStoreValueChars = 128 * 1024;
            private int maxStoreTotalChars = 512 * 1024;

            private Builder() {}

            public Builder timeout(Duration value) {
                this.timeout = value;
                return this;
            }

            public Builder maxStatements(long value) {
                this.maxStatements = value;
                return this;
            }

            public Builder maxToolCalls(int value) {
                this.maxToolCalls = value;
                return this;
            }

            public Builder maxConcurrentToolCalls(int value) {
                this.maxConcurrentToolCalls = value;
                return this;
            }

            public Builder maxOutputChars(int value) {
                this.maxOutputChars = value;
                return this;
            }

            public Builder maxOutputItems(int value) {
                this.maxOutputItems = value;
                return this;
            }

            public Builder maxStoreValueChars(int value) {
                this.maxStoreValueChars = value;
                return this;
            }

            public Builder maxStoreTotalChars(int value) {
                this.maxStoreTotalChars = value;
                return this;
            }

            public Limits build() {
                return new Limits(this);
            }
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
        private Limits.Builder limitsBuilder = Limits.builder();

        private Builder() {}

        public Builder limits(Limits value) {
            this.limitsBuilder = Objects.requireNonNull(value, "limits").toBuilder();
            return this;
        }

        public Builder timeout(Duration value) {
            this.limitsBuilder.timeout(value);
            return this;
        }

        public Builder maxStatements(long value) {
            this.limitsBuilder.maxStatements(value);
            return this;
        }

        public Builder maxToolCalls(int value) {
            this.limitsBuilder.maxToolCalls(value);
            return this;
        }

        public Builder maxConcurrentToolCalls(int value) {
            this.limitsBuilder.maxConcurrentToolCalls(value);
            return this;
        }

        public Builder maxOutputChars(int value) {
            this.limitsBuilder.maxOutputChars(value);
            return this;
        }

        public CodeSandbox build() {
            return new CodeSandbox(limitsBuilder.build());
        }
    }
}
