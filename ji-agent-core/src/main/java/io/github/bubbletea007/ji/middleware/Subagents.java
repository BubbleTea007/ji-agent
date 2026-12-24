package io.github.bubbletea007.ji.middleware;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.core.UsageReporter;

/**
 * Structured-concurrency asynchronous background subagent orchestration {@link AgentPlugin}.
 *
 * <p>Built strictly on {@code ji.core}'s public API (zero extra dependencies, zero core backdoors).
 * Exposes three orthogonal tools ({@code spawn_agent}, {@code await_agent} with {@code timeout_seconds=0}
 * for non-blocking polling, and {@code cancel_agent}) with bounded virtual-thread structured
 * teardown on parent exit or cancellation.
 */
public final class Subagents implements AgentPlugin {
    public static final String SPAWN_TOOL_NAME = "spawn_agent";
    public static final String AWAIT_TOOL_NAME = "await_agent";
    public static final String CANCEL_TOOL_NAME = "cancel_agent";

    public static final int DEFAULT_MAX_CONCURRENT = 4;
    public static final int DEFAULT_MAX_TOTAL_SPAWNS = 16;
    public static final int DEFAULT_MAX_RESULT_CHARS = 32_000;
    private static final long SHUTDOWN_JOIN_SECONDS = 5L;

    private static final RunContext.Key<RunScope> SCOPE_KEY = RunContext.Key.local("ji.subagents.scope");
    private static final AgentTool.Annotations VOLATILE_READ_ONLY =
            new AgentTool.Annotations(true, false, false, false);

    public record Spec(String name, String description, Agent agent) {
        public Spec {
            name = Objects.requireNonNull(name, "name").trim();
            if (name.isEmpty()) throw new IllegalArgumentException("Subagent name must not be blank");
            description = description == null ? "" : description.trim();
            agent = Objects.requireNonNull(agent, "agent");
        }
    }

    public enum Status {
        RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    public record TaskSnapshot(
            String taskId,
            String agentName,
            Status status,
            String output,
            String error,
            int turns,
            long elapsedMs,
            Usage usage) {
        public TaskSnapshot {
            output = output == null ? "" : output;
            error = error == null ? "" : error;
            usage = usage == null ? Usage.ZERO : usage;
        }
    }

    public record TaskEvent(String taskId, String agentName, Status status, long elapsedMs, String summary) {}

    private static final Schema SPAWN_SCHEMA = Schema.object()
            .required("agent", Schema.string("Name of the specialist subagent to spawn."))
            .required("task", Schema.string("Clear task or follow-up instruction for the subagent."))
            .optional(
                    "task_id",
                    Schema.string("Optional existing completed task_id to continue in the same subagent session."))
            .build();

    private static final Schema AWAIT_SCHEMA = Schema.object()
            .optional(
                    "task_ids",
                    Schema.array(Schema.string("Task IDs to wait for; omit to inspect or wait for all spawned tasks.")))
            .optional("mode", Schema.enumeration("Wait for ALL specified tasks or ANY first completion.", "ALL", "ANY"))
            .optional(
                    "timeout_seconds",
                    Schema.integer("Wait timeout in seconds (0 = non-blocking status poll, omit = wait until done)."))
            .build();

    private static final Schema CANCEL_SCHEMA = Schema.object()
            .required("task_id", Schema.string("Task ID of the running subagent to cancel."))
            .build();

    private final Map<String, Spec> specsByName;
    private final List<Spec> specs;
    private final int maxConcurrent;
    private final int maxTotalSpawns;
    private final int maxResultChars;
    private final Duration defaultSubagentTimeout;
    private final Consumer<TaskEvent> eventListener;

    private Subagents(
            Map<String, Spec> specsByName,
            int maxConcurrent,
            int maxTotalSpawns,
            int maxResultChars,
            Duration defaultSubagentTimeout,
            Consumer<TaskEvent> eventListener) {
        this.specsByName = Map.copyOf(specsByName);
        this.specs = List.copyOf(specsByName.values());
        this.maxConcurrent = maxConcurrent;
        this.maxTotalSpawns = maxTotalSpawns;
        this.maxResultChars = maxResultChars;
        this.defaultSubagentTimeout = defaultSubagentTimeout;
        this.eventListener = eventListener;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static List<TaskSnapshot> snapshots(RunContext context) {
        if (context == null) return List.of();
        RunScope scope = context.get(SCOPE_KEY);
        return scope == null ? List.of() : scope.snapshots();
    }

    public List<Spec> specs() {
        return specs;
    }

    public String renderSystemPromptSection() {
        if (specs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("# Background Subagents\n")
                .append("Delegate independent work in parallel using `")
                .append(SPAWN_TOOL_NAME)
                .append("`, poll (`timeout_seconds: 0`) or join (`mode: ALL|ANY`) with `")
                .append(AWAIT_TOOL_NAME)
                .append("`, and cancel with `")
                .append(CANCEL_TOOL_NAME)
                .append("`. Pass a completed `task_id` to `")
                .append(SPAWN_TOOL_NAME)
                .append("` to continue that subagent's session.\n\nAvailable subagents:\n");
        for (Spec spec : specs) {
            sb.append("- **").append(spec.name()).append("**");
            if (!spec.description().isEmpty()) sb.append(": ").append(spec.description());
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    @Override
    public void configure(Agent.Builder builder) {
        Objects.requireNonNull(builder, "builder");
        if (specs.isEmpty()) return;
        builder.interceptor(new AgentInterceptor() {
                    @Override
                    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                        RunScope scope = new RunScope(
                                call.agent().executor(),
                                call.cancellation(),
                                maxConcurrent,
                                maxTotalSpawns,
                                maxResultChars,
                                defaultSubagentTimeout,
                                eventListener);
                        call.context().set(SCOPE_KEY, scope);
                        try {
                            return next.proceed(call);
                        } finally {
                            scope.shutdownAll();
                        }
                    }
                })
                .tool(spawnTool())
                .tool(awaitTool())
                .tool(cancelTool())
                .appendSystemPrompt(renderSystemPromptSection());
    }

    private AgentTool<Map<String, Object>> spawnTool() {
        return AgentTool.ofMap(
                SPAWN_TOOL_NAME,
                "Start a specialist subagent asynchronously in the background (or continue a completed task_id) and return its task_id immediately.",
                SPAWN_SCHEMA,
                true,
                (args, ctx) -> {
                    ctx.cancellation().throwIfCancelled();
                    RunScope scope = requireScope(ctx);
                    String agentName = strArg(args, "agent");
                    String taskPrompt = strArg(args, "task");
                    String existingId = strArg(args, "task_id");
                    if (agentName.isEmpty()) return ToolResult.error("Subagent `agent` name is required.");
                    if (taskPrompt.isEmpty()) return ToolResult.error("Subagent `task` instruction is required.");
                    Spec spec = specsByName.get(agentName);
                    if (spec == null) {
                        List<String> valid = specs.stream().map(Spec::name).toList();
                        return ToolResult.error(
                                "Unknown subagent '" + agentName + "'. Available: " + String.join(", ", valid));
                    }
                    return scope.startTask(existingId, spec, taskPrompt, ctx.runContext(), ctx.usageReporter());
                });
    }

    private AgentTool<Map<String, Object>> awaitTool() {
        return AgentTool.ofMap(
                        AWAIT_TOOL_NAME,
                        "Wait for or poll (`timeout_seconds: 0`) one, multiple, or all background subagents (mode ALL or ANY) and return their results.",
                        AWAIT_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            RunScope scope = requireScope(ctx);
                            List<String> ids = new ArrayList<>();
                            if (args.get("task_ids") instanceof List<?> list) {
                                for (Object item : list) {
                                    if (item instanceof String s && !s.isBlank()) ids.add(s.trim());
                                }
                            }
                            boolean anyMode = "ANY".equals(strArg(args, "mode").toUpperCase(Locale.ROOT));
                            Long timeoutSec = args.get("timeout_seconds") instanceof Number n ? n.longValue() : null;
                            return scope.awaitTasks(ids, anyMode, timeoutSec, ctx.cancellation());
                        })
                .withAnnotations(VOLATILE_READ_ONLY);
    }

    private AgentTool<Map<String, Object>> cancelTool() {
        return AgentTool.ofMap(
                CANCEL_TOOL_NAME,
                "Cancel a running background subagent by task_id without cancelling sibling or parent tasks.",
                CANCEL_SCHEMA,
                true,
                (args, ctx) -> {
                    ctx.cancellation().throwIfCancelled();
                    String taskId = strArg(args, "task_id");
                    if (taskId.isEmpty()) return ToolResult.error("`task_id` is required.");
                    return requireScope(ctx).cancelTask(taskId);
                });
    }

    private static String strArg(Map<String, Object> args, String key) {
        return args.get(key) instanceof String s ? s.trim() : "";
    }

    private static RunScope requireScope(AgentTool.Context ctx) {
        RunScope scope = ctx.runContext().get(SCOPE_KEY);
        if (scope == null) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "Subagents plugin interceptor is not active on this run.");
        }
        return scope;
    }

    private static String previewOf(TaskSnapshot snap) {
        String raw = snap.status() == Status.FAILED ? snap.error() : snap.output();
        return raw.length() <= 160 ? raw : raw.substring(0, 160) + "...";
    }

    private static final class RunScope {
        private final Executor executor;
        private final CancellationToken parentCancel;
        private final Semaphore concurrencyPermits;
        private final int maxTotalSpawns;
        private final int maxResultChars;
        private final Duration defaultSubagentTimeout;
        private final Consumer<TaskEvent> eventListener;

        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<String, SubagentTask> tasks = new LinkedHashMap<>();
        private final AtomicInteger idSeq = new AtomicInteger();
        private int totalSpawns;
        private boolean closed;

        RunScope(
                Executor executor,
                CancellationToken parentCancel,
                int maxConcurrent,
                int maxTotalSpawns,
                int maxResultChars,
                Duration defaultSubagentTimeout,
                Consumer<TaskEvent> eventListener) {
            this.executor = executor;
            this.parentCancel = parentCancel;
            this.concurrencyPermits = new Semaphore(maxConcurrent);
            this.maxTotalSpawns = maxTotalSpawns;
            this.maxResultChars = maxResultChars;
            this.defaultSubagentTimeout = defaultSubagentTimeout;
            this.eventListener = eventListener;
        }

        ToolResult startTask(
                String existingId, Spec spec, String prompt, RunContext parentContext, UsageReporter parentUsage) {
            SubagentTask task;
            CancellationToken taskCancel;
            CompletableFuture<TaskSnapshot> completion = new CompletableFuture<>();
            long startedNanos = System.nanoTime();
            lock.lock();
            try {
                checkOpenLocked();
                if (totalSpawns >= maxTotalSpawns) {
                    return ToolResult.error("Subagent spawn limit reached (max " + maxTotalSpawns + " per run).");
                }
                if (existingId.isEmpty()) {
                    String taskId = "sub-" + idSeq.incrementAndGet();
                    task = new SubagentTask(taskId, spec, spec.agent().newSession(taskId));
                    tasks.put(taskId, task);
                } else {
                    task = tasks.get(existingId);
                    if (task == null) return ToolResult.error("Unknown subagent task_id: " + existingId);
                    if (!task.spec.name().equals(spec.name())) {
                        return ToolResult.error("Task '" + existingId + "' belongs to subagent '" + task.spec.name()
                                + "', not '" + spec.name() + "'.");
                    }
                    if (task.status != Status.COMPLETED) {
                        return ToolResult.error("Subagent '" + existingId + "' cannot be continued in status "
                                + task.status + " (await or spawn a new task instead).");
                    }
                }
                totalSpawns++;
                taskCancel = newTaskToken();
                task.startTurn(taskCancel, completion, startedNanos);
            } finally {
                lock.unlock();
            }
            dispatch(task, prompt, parentContext, taskCancel, startedNanos, parentUsage);
            return ToolResult.text(JsonCodec.write(
                    JsonCodec.obj("task_id", task.taskId, "agent", spec.name(), "status", Status.RUNNING.name())));
        }

        private void dispatch(
                SubagentTask task,
                String prompt,
                RunContext parentContext,
                CancellationToken taskCancel,
                long startedNanos,
                UsageReporter parentUsage) {
            UsageReporter taskReporter = (source, provider, modelId, usage) -> {
                if (usage != null && usage.totalTokens() > 0) {
                    lock.lock();
                    try {
                        task.cumulativeUsage = task.cumulativeUsage.plus(usage);
                    } finally {
                        lock.unlock();
                    }
                }
                if (parentUsage != null) parentUsage.record(source, provider, modelId, usage);
            };
            var childStream = task.session.stream(prompt)
                    .inheritContext(parentContext)
                    .usage(taskReporter, "tool:spawn_agent/" + task.spec.name())
                    .cancellation(taskCancel);
            emitEvent(new TaskEvent(task.taskId, task.spec.name(), Status.RUNNING, 0L, ""));

            Runnable work = () -> {
                boolean[] acquired = {false};
                try {
                    taskCancel.runInterruptibly(() -> {
                        concurrencyPermits.acquire();
                        acquired[0] = true;
                        return null;
                    });
                    taskCancel.throwIfCancelled();
                    AgentResponse res = childStream.complete();
                    long elapsed = elapsedMs(startedNanos);
                    Status st = res.isError() ? Status.FAILED : Status.COMPLETED;
                    String out = res.isError() ? "" : Interceptors.truncateMiddle(res.text(), maxResultChars);
                    String err = res.isError() ? res.errorMessage().orElse("Subagent failed") : "";
                    TaskSnapshot snap = finishTask(task, st, out, err, res.turns(), elapsed);
                    emitEvent(new TaskEvent(
                            task.taskId,
                            task.spec.name(),
                            st,
                            snap.elapsedMs(),
                            res.isError() ? err : previewOf(snap)));
                } catch (Exception e) {
                    long elapsed = elapsedMs(startedNanos);
                    boolean cancelled = taskCancel.isCancelled()
                            || (e instanceof JiException je && je.code() == JiException.Code.ABORTED);
                    Status st = cancelled ? Status.CANCELLED : Status.FAILED;
                    String msg = (e.getMessage() != null && !e.getMessage().isBlank())
                            ? e.getMessage()
                            : e.getClass().getSimpleName();
                    TaskSnapshot snap = finishTask(task, st, "", msg, 0, elapsed);
                    emitEvent(new TaskEvent(task.taskId, task.spec.name(), st, snap.elapsedMs(), msg));
                } finally {
                    if (acquired[0]) concurrencyPermits.release();
                    taskCancel.close();
                }
            };

            try {
                executor.execute(work);
            } catch (RejectedExecutionException rejected) {
                taskCancel.close();
                String msg = "Executor rejected subagent task: " + rejected.getMessage();
                TaskSnapshot snap = finishTask(task, Status.FAILED, "", msg, 0, 0L);
                emitEvent(new TaskEvent(task.taskId, task.spec.name(), Status.FAILED, snap.elapsedMs(), msg));
            }
        }

        private TaskSnapshot finishTask(
                SubagentTask task, Status status, String output, String error, int turns, long turnElapsedMs) {
            CompletableFuture<TaskSnapshot> toComplete;
            TaskSnapshot merged;
            lock.lock();
            try {
                task.cumulativeTurns += turns;
                task.cumulativeElapsedMs += turnElapsedMs;
                task.status = status;
                task.output = output;
                task.error = error;
                task.activeCancel = null;
                merged = task.snapshotLocked();
                toComplete = task.completion;
            } finally {
                lock.unlock();
            }
            if (toComplete != null) toComplete.complete(merged);
            return merged;
        }

        ToolResult awaitTasks(
                List<String> requestedIds, boolean anyMode, Long timeoutSeconds, CancellationToken toolCancel) {
            List<SubagentTask> targets;
            List<CompletableFuture<TaskSnapshot>> futures;
            lock.lock();
            try {
                if (requestedIds.isEmpty()) {
                    targets = List.copyOf(tasks.values());
                } else {
                    List<SubagentTask> found = new ArrayList<>(requestedIds.size());
                    Set<String> unknown = new LinkedHashSet<>();
                    for (String id : requestedIds) {
                        SubagentTask t = tasks.get(id);
                        if (t == null) unknown.add(id);
                        else found.add(t);
                    }
                    if (!unknown.isEmpty()) {
                        return ToolResult.error("Unknown subagent task_id(s): " + String.join(", ", unknown));
                    }
                    targets = found;
                }
                futures = targets.stream().map(t -> t.completion).toList();
            } finally {
                lock.unlock();
            }
            if (targets.isEmpty()) return ToolResult.text("No background subagents to wait for.");

            boolean pollOnly = timeoutSeconds != null && timeoutSeconds <= 0;
            boolean timedOut = false;
            if (!pollOnly) {
                CompletableFuture<?> barrier = anyMode
                        ? CompletableFuture.anyOf(futures.toArray(CompletableFuture[]::new))
                        : CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
                Duration waitTimeout = timeoutSeconds != null ? Duration.ofSeconds(timeoutSeconds) : null;
                try (CancellationToken waitCancel = waitTimeout != null
                        ? CancellationToken.withTimeout(waitTimeout, toolCancel)
                        : CancellationToken.linked(toolCancel)) {
                    waitCancel.await(barrier);
                } catch (JiException e) {
                    if (e.code() == JiException.Code.ABORTED && !toolCancel.isCancelled()) timedOut = true;
                    else throw e;
                }
            }

            List<TaskSnapshot> allSnaps;
            List<Map<String, Object>> results = new ArrayList<>(targets.size());
            lock.lock();
            try {
                for (SubagentTask task : targets) {
                    TaskSnapshot snap = task.snapshotLocked();
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("task_id", snap.taskId());
                    item.put("agent", snap.agentName());
                    item.put("status", snap.status().name());
                    item.put("turns", snap.turns());
                    item.put("elapsed_ms", snap.elapsedMs());
                    if (snap.status() == Status.COMPLETED) item.put("output", snap.output());
                    else if (!snap.error().isEmpty()) item.put("error", snap.error());
                    results.add(item);
                }
                allSnaps = snapshotsLocked();
            } finally {
                lock.unlock();
            }
            return ToolResult.text(JsonCodec.write(JsonCodec.obj("timed_out", timedOut, "tasks", results)))
                    .withDetails(allSnaps);
        }

        ToolResult cancelTask(String taskId) {
            CancellationToken toCancel;
            Status status;
            lock.lock();
            try {
                SubagentTask task = tasks.get(taskId);
                if (task == null) return ToolResult.error("Unknown subagent task_id: " + taskId);
                toCancel = task.activeCancel;
                status = task.status;
            } finally {
                lock.unlock();
            }
            if (toCancel != null) toCancel.cancel();
            return ToolResult.text(JsonCodec.write(
                    JsonCodec.obj("task_id", taskId, "cancelled", toCancel != null, "status", status.name())));
        }

        List<TaskSnapshot> snapshots() {
            lock.lock();
            try {
                return snapshotsLocked();
            } finally {
                lock.unlock();
            }
        }

        private List<TaskSnapshot> snapshotsLocked() {
            List<TaskSnapshot> out = new ArrayList<>(tasks.size());
            for (SubagentTask t : tasks.values()) out.add(t.snapshotLocked());
            return List.copyOf(out);
        }

        /** Structured teardown: cancel all running subagents, bounded-join completions, and close sessions. */
        void shutdownAll() {
            List<CancellationToken> toCancel = new ArrayList<>();
            List<CompletableFuture<TaskSnapshot>> running = new ArrayList<>();
            List<SubagentTask> allTasks;
            lock.lock();
            try {
                if (closed) return;
                closed = true;
                allTasks = List.copyOf(tasks.values());
                for (SubagentTask task : allTasks) {
                    if (task.activeCancel != null) toCancel.add(task.activeCancel);
                    if (task.completion != null && !task.completion.isDone()) running.add(task.completion);
                }
            } finally {
                lock.unlock();
            }
            for (CancellationToken token : toCancel) token.cancel();
            if (!running.isEmpty()) {
                try {
                    CompletableFuture.allOf(running.toArray(CompletableFuture[]::new))
                            .orTimeout(SHUTDOWN_JOIN_SECONDS, TimeUnit.SECONDS)
                            .exceptionally(ignored -> null)
                            .join();
                } catch (RuntimeException ignored) {
                }
            }
            for (SubagentTask task : allTasks) {
                CompletableFuture<TaskSnapshot> pending;
                TaskSnapshot snap;
                boolean stillRunning;
                lock.lock();
                try {
                    pending = task.completion;
                    stillRunning = pending != null && !pending.isDone();
                    if (stillRunning) {
                        task.status = Status.CANCELLED;
                        task.error = "Subagent shutdown timed out";
                        task.activeCancel = null;
                    }
                    snap = task.snapshotLocked();
                } finally {
                    lock.unlock();
                }
                if (stillRunning) {
                    pending.complete(snap);
                    Thread.ofVirtual().name("ji-subagent-close").start(() -> closeQuietly(task.session));
                } else {
                    closeQuietly(task.session);
                }
            }
        }

        private static void closeQuietly(AgentSession session) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
            }
        }

        private CancellationToken newTaskToken() {
            return defaultSubagentTimeout != null
                    ? CancellationToken.withTimeout(defaultSubagentTimeout, parentCancel)
                    : CancellationToken.linked(parentCancel);
        }

        private void checkOpenLocked() {
            if (closed || parentCancel.isCancelled()) {
                throw new JiException(JiException.Code.ABORTED, "Parent run is cancelled.");
            }
        }

        private void emitEvent(TaskEvent event) {
            if (eventListener == null) return;
            try {
                eventListener.accept(event);
            } catch (RuntimeException ignored) {
            }
        }

        private static long elapsedMs(long startedNanos) {
            return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        }
    }

    private static final class SubagentTask {
        final String taskId;
        final Spec spec;
        final AgentSession session;

        Status status = Status.RUNNING;
        String output = "";
        String error = "";
        int cumulativeTurns;
        long cumulativeElapsedMs;
        Usage cumulativeUsage = Usage.ZERO;
        long currentStartedNanos;
        CancellationToken activeCancel;
        CompletableFuture<TaskSnapshot> completion;

        SubagentTask(String taskId, Spec spec, AgentSession session) {
            this.taskId = taskId;
            this.spec = spec;
            this.session = session;
        }

        void startTurn(CancellationToken cancel, CompletableFuture<TaskSnapshot> future, long startedNanos) {
            this.status = Status.RUNNING;
            this.output = "";
            this.error = "";
            this.activeCancel = cancel;
            this.completion = future;
            this.currentStartedNanos = startedNanos;
        }

        TaskSnapshot snapshotLocked() {
            long elapsed = status == Status.RUNNING
                    ? cumulativeElapsedMs + Math.max(0L, (System.nanoTime() - currentStartedNanos) / 1_000_000L)
                    : cumulativeElapsedMs;
            return new TaskSnapshot(
                    taskId, spec.name(), status, output, error, cumulativeTurns, elapsed, cumulativeUsage);
        }
    }

    public static final class Builder {
        private final Map<String, Spec> specs = new LinkedHashMap<>();
        private int maxConcurrent = DEFAULT_MAX_CONCURRENT;
        private int maxTotalSpawns = DEFAULT_MAX_TOTAL_SPAWNS;
        private int maxResultChars = DEFAULT_MAX_RESULT_CHARS;
        private Duration defaultSubagentTimeout;
        private Consumer<TaskEvent> eventListener;

        private Builder() {}

        public Builder agent(String name, String description, Agent agent) {
            Spec spec = new Spec(name, description, agent);
            specs.put(spec.name(), spec);
            return this;
        }

        public Builder spec(Spec spec) {
            Objects.requireNonNull(spec, "spec");
            specs.put(spec.name(), spec);
            return this;
        }

        public Builder specs(Collection<Spec> extra) {
            if (extra != null) extra.forEach(this::spec);
            return this;
        }

        public Builder maxConcurrent(int value) {
            if (value < 1) throw new IllegalArgumentException("maxConcurrent must be >= 1");
            this.maxConcurrent = value;
            return this;
        }

        public Builder maxTotalSpawns(int value) {
            if (value < 1) throw new IllegalArgumentException("maxTotalSpawns must be >= 1");
            this.maxTotalSpawns = value;
            return this;
        }

        public Builder maxResultChars(int value) {
            if (value < 256) throw new IllegalArgumentException("maxResultChars must be >= 256");
            this.maxResultChars = value;
            return this;
        }

        public Builder defaultSubagentTimeout(Duration timeout) {
            if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
                throw new IllegalArgumentException("defaultSubagentTimeout must be positive");
            }
            this.defaultSubagentTimeout = timeout;
            return this;
        }

        public Builder onTaskEvent(Consumer<TaskEvent> listener) {
            this.eventListener = listener;
            return this;
        }

        public Subagents build() {
            return new Subagents(
                    specs, maxConcurrent, maxTotalSpawns, maxResultChars, defaultSubagentTimeout, eventListener);
        }
    }
}
