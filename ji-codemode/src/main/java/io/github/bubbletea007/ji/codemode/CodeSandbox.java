package io.github.bubbletea007.ji.codemode;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;

/**
 * Isolated JavaScript execution sandbox for programmatic tool calling.
 *
 * <p>Executes model-authored ES2024 scripts with zero host filesystem, network, process, thread, or
 * reflection access. Scripts can only invoke injected {@link ToolSpec} functions (supporting
 * concurrent {@code Promise.all} on Java 21 Virtual Threads), emit {@link Content} blocks
 * ({@code text()}, {@code console.*}, {@code image()}), and read/write bounded JSON state via
 * {@code store()}/{@code load()}.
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

    /** Audit record of one nested tool invocation issued during a script execution. */
    public record ToolInvocation(String toolName, Map<String, Object> arguments, boolean isError, long durationMs) {
        public ToolInvocation {
            toolName = Objects.requireNonNull(toolName, "toolName");
            arguments = JsonCodec.immutableMap(arguments);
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
            List<Content> outputs,
            List<ToolInvocation> calls,
            ErrorInfo error,
            long durationMs) {
        public Result {
            outputs = outputs == null ? List.of() : List.copyOf(outputs);
            calls = calls == null ? List.of() : List.copyOf(calls);
        }
    }

    record Limits(
            Duration timeout,
            long maxStatements,
            int maxToolCalls,
            int maxConcurrentToolCalls,
            int maxOutputChars,
            int maxOutputItems,
            int maxStoreValueChars,
            int maxStoreTotalChars) {
        static final Limits DEFAULT =
                new Limits(Duration.ofSeconds(30), 1_000_000L, 64, 8, 64 * 1024, 1_000, 128 * 1024, 512 * 1024);

        Limits {
            if (timeout == null || timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("timeout must be positive");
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
    }

    record StoreDelta(Map<String, Object> set, Set<String> deleted) {
        static final StoreDelta EMPTY = new StoreDelta(Map.of(), Set.of());

        StoreDelta {
            set = (set == null || set.isEmpty()) ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(set));
            deleted = (deleted == null || deleted.isEmpty()) ? Set.of() : Set.copyOf(deleted);
        }

        boolean isEmpty() {
            return set.isEmpty() && deleted.isEmpty();
        }

        void applyTo(Map<String, Object> target) {
            for (String key : deleted) target.remove(key);
            target.putAll(set);
        }
    }

    record Execution(Result result, StoreDelta storeDelta) {}

    private final Limits limits;
    private final GraalJsRuntime runtime;

    private CodeSandbox(Limits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.runtime = new GraalJsRuntime();
    }

    /** Creates a new sandbox with default safety limits. */
    public static CodeSandbox create() {
        return new CodeSandbox(Limits.DEFAULT);
    }

    public static Builder builder() {
        return new Builder();
    }

    int maxOutputChars() {
        return limits.maxOutputChars();
    }

    public Result execute(String code, List<ToolSpec> tools) {
        return execute(code, tools, null, CancellationToken.none());
    }

    /**
     * Executes {@code code} with {@code tools}, optional mutable JSON {@code store} (updated
     * atomically only when the script succeeds), and cooperative {@code cancel}.
     */
    public Result execute(String code, List<ToolSpec> tools, Map<String, Object> store, CancellationToken cancel) {
        Objects.requireNonNull(code, "code");
        List<ToolSpec> safeTools = tools == null ? List.of() : List.copyOf(tools);
        Map<String, Object> snapshot;
        if (store == null) {
            snapshot = Map.of();
        } else {
            synchronized (store) {
                snapshot = store.isEmpty() ? Map.of() : new LinkedHashMap<>(store);
            }
        }
        CancellationToken effectiveCancel = cancel == null ? CancellationToken.none() : cancel;
        Execution exec = runtime.execute(code, safeTools, snapshot, limits, effectiveCancel);
        if (exec.result().ok() && store != null && !exec.storeDelta().isEmpty()) {
            synchronized (store) {
                exec.storeDelta().applyTo(store);
            }
        }
        return exec.result();
    }

    @Override
    public void close() {
        runtime.close();
    }

    public static final class Builder {
        private Duration timeout = Limits.DEFAULT.timeout();
        private long maxStatements = Limits.DEFAULT.maxStatements();
        private int maxToolCalls = Limits.DEFAULT.maxToolCalls();
        private int maxConcurrentToolCalls = Limits.DEFAULT.maxConcurrentToolCalls();
        private int maxOutputChars = Limits.DEFAULT.maxOutputChars();
        private int maxOutputItems = Limits.DEFAULT.maxOutputItems();
        private int maxStoreValueChars = Limits.DEFAULT.maxStoreValueChars();
        private int maxStoreTotalChars = Limits.DEFAULT.maxStoreTotalChars();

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

        public CodeSandbox build() {
            return new CodeSandbox(new Limits(
                    timeout,
                    maxStatements,
                    maxToolCalls,
                    maxConcurrentToolCalls,
                    maxOutputChars,
                    maxOutputItems,
                    maxStoreValueChars,
                    maxStoreTotalChars));
        }
    }
}
