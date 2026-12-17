package io.github.bubbletea007.ji.middleware;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

/**
 * Structured-concurrency asynchronous background subagent orchestration {@link AgentPlugin}.
 *
 * <p>Built strictly on {@code ji.core}'s public API (zero extra dependencies, zero core backdoors).
 * Exposes four fixed tools ({@code spawn_agent}, {@code await_agent}, {@code poll_agents},
 * {@code cancel_agent}) so a coordinator agent can dispatch multiple specialist subagents in
 * parallel on Virtual Threads, continue working, follow up on completed subagent sessions, race or
 * join completions ({@code ALL} / {@code ANY}), roll up token usage without double-counting, and
 * automatically cancel/close all child sessions when the parent run finishes or cancels.
 */
public final class Subagents implements AgentPlugin {
    public static final String SPAWN_TOOL_NAME = "spawn_agent";
    public static final String AWAIT_TOOL_NAME = "await_agent";
    public static final String POLL_TOOL_NAME = "poll_agents";
    public static final String CANCEL_TOOL_NAME = "cancel_agent";

    public static final int DEFAULT_MAX_CONCURRENT = 4;
    public static final int DEFAULT_MAX_TOTAL_SPAWNS = 16;
    public static final int DEFAULT_MAX_RESULT_CHARS = 32_000;

    private static final RunContext.Key<RunScope> SCOPE_KEY = RunContext.Key.local("ji.subagents.scope");

    /** Named specialist subagent specification. */
    public record Spec(String name, String description, Agent agent) {
        public Spec {
            name = Objects.requireNonNull(name, "name").trim();
            if (name.isEmpty()) throw new IllegalArgumentException("Subagent name must not be blank");
            description = description == null ? "" : description.trim();
            agent = Objects.requireNonNull(agent, "agent");
        }
    }

    /** Lifecycle status of a background subagent task. */
    public enum Status {
        RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    /** Immutable point-in-time snapshot of a background subagent task. */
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

    /** Lifecycle event emitted when a background subagent starts or reaches a terminal state. */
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
                    Schema.array(
                            Schema.string("Task IDs to wait for; omit to wait for all active or uncollected tasks.")))
            .optional("mode", Schema.enumeration("Wait for ALL specified tasks or ANY first completion.", "ALL", "ANY"))
            .optional("timeout_seconds", Schema.integer("Optional wait timeout in seconds (>= 1)."))
            .build();

    private static final Schema POLL_SCHEMA = Schema.object().build();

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

    /** Returns an immutable snapshot of all subagent tasks spawned in {@code context}. */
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
                .append("You can delegate independent tasks in parallel without blocking using `")
                .append(SPAWN_TOOL_NAME)
                .append("`, check progress with `")
                .append(POLL_TOOL_NAME)
                .append("`, collect results with `")
                .append(AWAIT_TOOL_NAME)
                .append("` (mode `ALL` or `ANY`), and cancel unwanted tasks with `")
                .append(CANCEL_TOOL_NAME)
                .append("`. Pass a completed `task_id` to `")
                .append(SPAWN_TOOL_NAME)
                .append("` to continue that subagent's session.\n\n")
                .append("Available subagents:\n");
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
        builder.interceptor(lifecycleInterceptor());
        builder.tool(spawnTool());
        builder.tool(awaitTool());
        builder.tool(pollTool());
        builder.tool(cancelTool());
        builder.appendSystemPrompt(renderSystemPromptSection());
    }

    private AgentInterceptor lifecycleInterceptor() {
        return new AgentInterceptor() {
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
        };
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
                    String agentName = args.get("agent") instanceof String s ? s.trim() : "";
                    String taskPrompt = args.get("task") instanceof String s ? s.trim() : "";
                    String existingId = args.get("task_id") instanceof String s ? s.trim() : "";
                    if (agentName.isEmpty()) return ToolResult.error("Subagent `agent` name is required.");
                    if (taskPrompt.isEmpty()) return ToolResult.error("Subagent `task` instruction is required.");

                    Spec spec = specsByName.get(agentName);
                    if (spec == null) {
                        List<String> valid = specs.stream().map(Spec::name).toList();
                        return ToolResult.error(
                                "Unknown subagent '" + agentName + "'. Available: " + String.join(", ", valid));
                    }
                    if (!existingId.isEmpty()) {
                        return scope.continueTask(existingId, spec, taskPrompt, ctx.runContext());
                    }
                    return scope.spawnTask(spec, taskPrompt, ctx.runContext());
                });
    }

    private AgentTool<Map<String, Object>> awaitTool() {
        return AgentTool.ofMap(
                        AWAIT_TOOL_NAME,
                        "Wait for one, multiple, or all background subagents to complete (mode ALL or ANY) and return their results.",
                        AWAIT_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            RunScope scope = requireScope(ctx);
                            List<String> requestedIds = new ArrayList<>();
                            if (args.get("task_ids") instanceof List<?> list) {
                                for (Object item : list) {
                                    if (item instanceof String s && !s.isBlank()) requestedIds.add(s.trim());
                                }
                            }
                            String mode = args.get("mode") instanceof String s
                                    ? s.trim().toUpperCase(Locale.ROOT)
                                    : "ALL";
                            Duration waitTimeout = null;
                            if (args.get("timeout_seconds") instanceof Number n && n.longValue() > 0) {
                                waitTimeout = Duration.ofSeconds(n.longValue());
                            }
                            return scope.awaitTasks(requestedIds, "ANY".equals(mode), waitTimeout, ctx.cancellation());
                        })
                .readOnly();
    }

    private AgentTool<Map<String, Object>> pollTool() {
        return AgentTool.ofMap(
                        POLL_TOOL_NAME,
                        "Return a non-blocking status snapshot of all background subagents spawned in this run.",
                        POLL_SCHEMA,
                        true,
                        (args, ctx) -> {
                            ctx.cancellation().throwIfCancelled();
                            RunScope scope = requireScope(ctx);
                            List<TaskSnapshot> snaps = scope.snapshots();
                            if (snaps.isEmpty()) return ToolResult.text("No background subagents have been spawned.");
                            List<Map<String, Object>> payload = new ArrayList<>(snaps.size());
                            for (TaskSnapshot snap : snaps) {
                                payload.add(JsonCodec.obj(
                                        "task_id", snap.taskId(),
                                        "agent", snap.agentName(),
                                        "status", snap.status().name(),
                                        "turns", snap.turns(),
                                        "elapsed_ms", snap.elapsedMs(),
                                        "preview", previewOf(snap)));
                            }
                            return ToolResult.text(JsonCodec.write(payload));
                        })
                .readOnly();
    }

    private AgentTool<Map<String, Object>> cancelTool() {
        return AgentTool.ofMap(
                CANCEL_TOOL_NAME,
                "Cancel a running background subagent by task_id without cancelling sibling or parent tasks.",
                CANCEL_SCHEMA,
                true,
                (args, ctx) -> {
                    ctx.cancellation().throwIfCancelled();
                    RunScope scope = requireScope(ctx);
                    String taskId = args.get("task_id") instanceof String s ? s.trim() : "";
                    if (taskId.isEmpty()) return ToolResult.error("`task_id` is required.");
                    return scope.cancelTask(taskId);
                });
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
        if (raw.length() <= 160) return raw;
        return raw.substring(0, 160) + "...";
    }

    private static final class RunScope {
        private final Executor executor;
        private final CancellationToken parentCancel;
        private final Semaphore concurrencyPermits;
        private final int maxTotalSpawns;
        private final int maxResultChars;
        private final Duration defaultSubagentTimeout;
        private final Consumer<TaskEvent> eventListener;

        private final AtomicInteger idSeq = new AtomicInteger();
        private final AtomicInteger totalSpawns = new AtomicInteger();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Map<String, SubagentTask> tasks = new ConcurrentHashMap<>();
        private final List<String> taskOrder = java.util.Collections.synchronizedList(new ArrayList<>());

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

        ToolResult spawnTask(Spec spec, String prompt, RunContext parentContext) {
            if (closed.get() || parentCancel.isCancelled()) {
                throw new JiException(JiException.Code.ABORTED, "Parent run is cancelled.");
            }
            if (totalSpawns.incrementAndGet() > maxTotalSpawns) {
                totalSpawns.decrementAndGet();
                return ToolResult.error("Subagent spawn limit reached (max " + maxTotalSpawns + " per run).");
            }
            String taskId = "sub-" + idSeq.incrementAndGet();
            AgentSession session = spec.agent().newSession(taskId);
            SubagentTask task = new SubagentTask(taskId, spec, session);
            tasks.put(taskId, task);
            taskOrder.add(taskId);
            launchExecution(task, prompt, parentContext);
            return ToolResult.text(JsonCodec.write(
                    JsonCodec.obj("task_id", taskId, "agent", spec.name(), "status", Status.RUNNING.name())));
        }

        ToolResult continueTask(String taskId, Spec spec, String prompt, RunContext parentContext) {
            if (closed.get() || parentCancel.isCancelled()) {
                throw new JiException(JiException.Code.ABORTED, "Parent run is cancelled.");
            }
            SubagentTask task = tasks.get(taskId);
            if (task == null) {
                return ToolResult.error("Unknown subagent task_id: " + taskId);
            }
            if (!task.spec.name().equals(spec.name())) {
                return ToolResult.error("Task '" + taskId + "' belongs to subagent '" + task.spec.name() + "', not '"
                        + spec.name() + "'.");
            }
            if (!task.prepareContinuation()) {
                return ToolResult.error("Subagent '" + taskId + "' cannot be continued in status " + task.status()
                        + " (await or spawn a new task instead).");
            }
            if (totalSpawns.incrementAndGet() > maxTotalSpawns) {
                totalSpawns.decrementAndGet();
                task.revertFailedContinuation();
                return ToolResult.error("Subagent spawn limit reached (max " + maxTotalSpawns + " per run).");
            }
            launchExecution(task, prompt, parentContext);
            return ToolResult.text(JsonCodec.write(
                    JsonCodec.obj("task_id", taskId, "agent", spec.name(), "status", Status.RUNNING.name())));
        }

        private void launchExecution(SubagentTask task, String prompt, RunContext parentContext) {
            CancellationToken taskCancel = defaultSubagentTimeout != null
                    ? CancellationToken.withTimeout(defaultSubagentTimeout, parentCancel)
                    : CancellationToken.linked(parentCancel);
            var childStream =
                    task.session.stream(prompt).inheritContext(parentContext).cancellation(taskCancel);
            CompletableFuture<TaskSnapshot> completion = new CompletableFuture<>();
            long startedNanos = System.nanoTime();
            task.startTurn(taskCancel, completion, startedNanos);
            emitEvent(new TaskEvent(task.taskId, task.spec.name(), Status.RUNNING, 0L, ""));

            Runnable work = () -> {
                boolean acquired = false;
                try {
                    taskCancel.runInterruptibly(() -> {
                        concurrencyPermits.acquire();
                        return null;
                    });
                    acquired = true;
                    taskCancel.throwIfCancelled();

                    AgentResponse response = childStream.complete();

                    long elapsed = elapsedMs(startedNanos);
                    if (response.isError()) {
                        String err = response.errorMessage().orElse("Subagent failed");
                        TaskSnapshot snap = new TaskSnapshot(
                                task.taskId,
                                task.spec.name(),
                                Status.FAILED,
                                "",
                                err,
                                response.turns(),
                                elapsed,
                                response.usage());
                        task.finishTurn(snap, response.usage());
                        emitEvent(new TaskEvent(task.taskId, task.spec.name(), Status.FAILED, elapsed, err));
                    } else {
                        String text = Interceptors.truncateMiddle(response.text(), maxResultChars);
                        TaskSnapshot snap = new TaskSnapshot(
                                task.taskId,
                                task.spec.name(),
                                Status.COMPLETED,
                                text,
                                "",
                                response.turns(),
                                elapsed,
                                response.usage());
                        task.finishTurn(snap, response.usage());
                        emitEvent(new TaskEvent(
                                task.taskId, task.spec.name(), Status.COMPLETED, elapsed, previewOf(snap)));
                    }
                } catch (Throwable t) {
                    long elapsed = elapsedMs(startedNanos);
                    boolean cancelled = taskCancel.isCancelled()
                            || (t instanceof JiException je && je.code() == JiException.Code.ABORTED);
                    Status status = cancelled ? Status.CANCELLED : Status.FAILED;
                    String msg = t.getMessage() != null && !t.getMessage().isBlank()
                            ? t.getMessage()
                            : t.getClass().getSimpleName();
                    TaskSnapshot snap =
                            new TaskSnapshot(task.taskId, task.spec.name(), status, "", msg, 0, elapsed, Usage.ZERO);
                    task.finishTurn(snap, Usage.ZERO);
                    emitEvent(new TaskEvent(task.taskId, task.spec.name(), status, elapsed, msg));
                } finally {
                    if (acquired) concurrencyPermits.release();
                    taskCancel.close();
                    if (closed.get()) task.closeSessionSafely();
                }
            };

            try {
                executor.execute(work);
            } catch (RejectedExecutionException rejected) {
                taskCancel.close();
                TaskSnapshot snap = new TaskSnapshot(
                        task.taskId,
                        task.spec.name(),
                        Status.FAILED,
                        "",
                        "Executor rejected subagent task: " + rejected.getMessage(),
                        0,
                        0L,
                        Usage.ZERO);
                task.finishTurn(snap, Usage.ZERO);
                if (closed.get()) task.closeSessionSafely();
            }
        }

        ToolResult awaitTasks(
                List<String> requestedIds, boolean anyMode, Duration waitTimeout, CancellationToken toolCancel) {
            List<SubagentTask> targets = resolveTargets(requestedIds);
            if (targets == null) {
                Set<String> unknown = new java.util.LinkedHashSet<>();
                for (String id : requestedIds) if (!tasks.containsKey(id)) unknown.add(id);
                return ToolResult.error("Unknown subagent task_id(s): " + String.join(", ", unknown));
            }
            if (targets.isEmpty()) {
                return ToolResult.text("No background subagents to wait for.");
            }

            List<CompletableFuture<TaskSnapshot>> futures =
                    targets.stream().map(SubagentTask::completion).toList();
            CompletableFuture<?> barrier = anyMode
                    ? CompletableFuture.anyOf(futures.toArray(CompletableFuture[]::new))
                    : CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));

            boolean timedOut = false;
            try (CancellationToken waitCancel = waitTimeout != null
                    ? CancellationToken.withTimeout(waitTimeout, toolCancel)
                    : CancellationToken.linked(toolCancel)) {
                waitCancel.await(barrier);
            } catch (JiException e) {
                if (e.code() == JiException.Code.ABORTED && !toolCancel.isCancelled()) {
                    timedOut = true;
                } else {
                    throw e;
                }
            }

            Usage deltaUsage = Usage.ZERO;
            List<Map<String, Object>> results = new ArrayList<>(targets.size());
            for (SubagentTask task : targets) {
                TaskSnapshot snap = task.snapshot();
                if (snap.status() != Status.RUNNING) {
                    deltaUsage = deltaUsage.plus(task.claimUnreportedUsage());
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("task_id", snap.taskId());
                item.put("agent", snap.agentName());
                item.put("status", snap.status().name());
                item.put("turns", snap.turns());
                item.put("elapsed_ms", snap.elapsedMs());
                if (snap.status() == Status.COMPLETED) {
                    item.put("output", snap.output());
                } else if (!snap.error().isEmpty()) {
                    item.put("error", snap.error());
                }
                results.add(item);
            }

            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("timed_out", timedOut);
            envelope.put("tasks", results);
            ToolResult base = ToolResult.text(JsonCodec.write(envelope)).withDetails(snapshots());
            return deltaUsage.totalTokens() > 0 ? base.withUsage(deltaUsage) : base;
        }

        private List<SubagentTask> resolveTargets(List<String> requestedIds) {
            if (requestedIds.isEmpty()) {
                List<SubagentTask> all = new ArrayList<>();
                synchronized (taskOrder) {
                    for (String id : taskOrder) {
                        SubagentTask t = tasks.get(id);
                        if (t != null) all.add(t);
                    }
                }
                return all;
            }
            List<SubagentTask> out = new ArrayList<>(requestedIds.size());
            for (String id : requestedIds) {
                SubagentTask t = tasks.get(id);
                if (t == null) return null;
                out.add(t);
            }
            return out;
        }

        ToolResult cancelTask(String taskId) {
            SubagentTask task = tasks.get(taskId);
            if (task == null) {
                return ToolResult.error("Unknown subagent task_id: " + taskId);
            }
            boolean cancelled = task.cancel();
            return ToolResult.text(JsonCodec.write(JsonCodec.obj(
                    "task_id", taskId,
                    "cancelled", cancelled,
                    "status", task.status().name())));
        }

        List<TaskSnapshot> snapshots() {
            List<TaskSnapshot> out = new ArrayList<>();
            synchronized (taskOrder) {
                for (String id : taskOrder) {
                    SubagentTask t = tasks.get(id);
                    if (t != null) out.add(t.snapshot());
                }
            }
            return List.copyOf(out);
        }

        void shutdownAll() {
            if (!closed.compareAndSet(false, true)) return;
            for (SubagentTask task : tasks.values()) {
                task.cancel();
                task.closeSessionSafely();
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

        private final Object lock = new Object();
        private Status status = Status.RUNNING;
        private boolean active;
        private boolean sessionClosed;
        private long startedNanos = System.nanoTime();
        private CancellationToken currentCancel;
        private CompletableFuture<TaskSnapshot> currentCompletion = new CompletableFuture<>();
        private TaskSnapshot lastSnapshot;
        private Usage unreportedUsage = Usage.ZERO;
        private Usage cumulativeUsage = Usage.ZERO;
        private int cumulativeTurns;

        SubagentTask(String taskId, Spec spec, AgentSession session) {
            this.taskId = taskId;
            this.spec = spec;
            this.session = session;
            this.lastSnapshot = new TaskSnapshot(taskId, spec.name(), Status.RUNNING, "", "", 0, 0L, Usage.ZERO);
        }

        boolean prepareContinuation() {
            synchronized (lock) {
                if (active || sessionClosed || status != Status.COMPLETED) return false;
                active = true;
                status = Status.RUNNING;
                return true;
            }
        }

        void revertFailedContinuation() {
            synchronized (lock) {
                active = false;
                status = Status.COMPLETED;
            }
        }

        void startTurn(CancellationToken cancel, CompletableFuture<TaskSnapshot> completion, long startedNanos) {
            synchronized (lock) {
                this.active = true;
                this.status = Status.RUNNING;
                this.currentCancel = cancel;
                this.currentCompletion = completion;
                this.startedNanos = startedNanos;
                this.lastSnapshot = new TaskSnapshot(
                        taskId, spec.name(), Status.RUNNING, "", "", cumulativeTurns, 0L, cumulativeUsage);
            }
        }

        void finishTurn(TaskSnapshot turnSnap, Usage turnUsage) {
            CompletableFuture<TaskSnapshot> toComplete;
            TaskSnapshot merged;
            synchronized (lock) {
                this.active = false;
                this.status = turnSnap.status();
                this.currentCancel = null;
                this.cumulativeTurns += turnSnap.turns();
                if (turnUsage != null && turnUsage.totalTokens() > 0) {
                    this.cumulativeUsage = this.cumulativeUsage.plus(turnUsage);
                    this.unreportedUsage = this.unreportedUsage.plus(turnUsage);
                }
                merged = new TaskSnapshot(
                        taskId,
                        spec.name(),
                        turnSnap.status(),
                        turnSnap.output(),
                        turnSnap.error(),
                        cumulativeTurns,
                        turnSnap.elapsedMs(),
                        cumulativeUsage);
                this.lastSnapshot = merged;
                toComplete = this.currentCompletion;
            }
            toComplete.complete(merged);
        }

        boolean cancel() {
            CancellationToken toCancel;
            synchronized (lock) {
                if (!active || currentCancel == null) return false;
                toCancel = currentCancel;
            }
            toCancel.cancel();
            return true;
        }

        void closeSessionSafely() {
            boolean shouldClose;
            synchronized (lock) {
                if (active || sessionClosed) return;
                sessionClosed = true;
                shouldClose = true;
            }
            if (shouldClose) {
                try {
                    session.close();
                } catch (RuntimeException ignored) {
                }
            }
        }

        Status status() {
            synchronized (lock) {
                return status;
            }
        }

        CompletableFuture<TaskSnapshot> completion() {
            synchronized (lock) {
                return currentCompletion;
            }
        }

        TaskSnapshot snapshot() {
            synchronized (lock) {
                if (status == Status.RUNNING) {
                    long elapsed = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                    return new TaskSnapshot(
                            taskId, spec.name(), Status.RUNNING, "", "", cumulativeTurns, elapsed, cumulativeUsage);
                }
                return lastSnapshot;
            }
        }

        Usage claimUnreportedUsage() {
            synchronized (lock) {
                Usage u = unreportedUsage;
                unreportedUsage = Usage.ZERO;
                return u;
            }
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
