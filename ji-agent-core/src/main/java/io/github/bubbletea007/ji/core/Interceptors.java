package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Context;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.core.AgentInterceptor.Chain;
import io.github.bubbletea007.ji.core.AgentInterceptor.ModelCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.RunCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.ToolCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnCall;
import io.github.bubbletea007.ji.core.AgentInterceptor.TurnOutcome;

/**
 * Built-in, zero-dependency production runtime middleware for {@link Agent} (symmetric with
 * {@link io.github.bubbletea007.ji.ai.Models} and {@link AgentTools}).
 *
 * <p>Every interceptor returned by this class is thread-safe for singleton {@link Agent} instances,
 * concurrent sessions, parallel tool batches, and eager streaming tool dispatch.
 */
public final class Interceptors {
    private static final String DEFAULT_WRAP_UP_PROMPT =
            "Budget limit reached. Stop calling tools and provide your best final answer based solely on the "
                    + "evidence gathered so far.";

    private Interceptors() {}

    /** Input validator used by {@link #parallelGuard(InputGuard, boolean)}. */
    @FunctionalInterface
    public interface InputGuard {
        /** Returns a non-blank denial reason to trigger the tripwire, or {@code null}/blank to allow. */
        String check(RunCall call) throws Exception;
    }

    /** External store callback used by {@link #offloadToolOutput(int, OutputOffloader)}. */
    @FunctionalInterface
    public interface OutputOffloader {
        /** Persists oversized tool output and returns a retrievable locator (file path, URI, or ID). */
        String offload(ToolCall call, String fullText) throws Exception;
    }

    /** Write-triggered invalidation predicate for {@link #cacheReadOnlyTools(Duration, int, CacheInvalidator)}. */
    @FunctionalInterface
    public interface CacheInvalidator {
        /** Returns {@code true} if {@code writeCall} should evict the cached read entry. */
        boolean shouldInvalidate(ToolCall writeCall, String cachedToolName, Map<String, Object> cachedArguments);
    }

    /** Completed tool execution observed earlier in the current run, passed to {@link ToolPolicy}. */
    public record ToolRecord(String toolName, Map<String, Object> arguments, boolean isError) {
        public ToolRecord {
            Objects.requireNonNull(toolName, "toolName");
            arguments = JsonCodec.immutableMap(arguments);
        }
    }

    /** Stateful per-run precondition / FSM monitor evaluated before each tool executes. */
    @FunctionalInterface
    public interface ToolPolicy {
        /**
         * Evaluates {@code nextCall} against prior tool executions in the same run. Return a
         * non-blank corrective message to reject the call (fed back to the model as a
         * {@link ToolResult#error}), or {@code null}/blank to allow.
         */
        String check(List<ToolRecord> completedInRun, ToolCall nextCall);
    }

    /** Deterministic pre-finish verifier used by {@link #verifyBeforeFinish(int, Verifier)}. */
    @FunctionalInterface
    public interface Verifier {
        /**
         * Inspects a candidate final turn (with no pending tool calls). Return a non-blank
         * diagnostic message to force another corrective turn, or {@code null}/blank to accept.
         */
        String verify(TurnOutcome outcome) throws Exception;
    }

    /**
     * Appends an ephemeral trailing user message for each model call without modifying the static
     * {@code systemPrompt} or persisting to {@link AgentSession.History}. Ideal for volatile state
     * (current time, live workspace metadata) or periodic plan recitation while preserving KV-cache.
     */
    public static AgentInterceptor dynamicContext(Function<ModelCall, String> provider) {
        Objects.requireNonNull(provider, "provider");
        return AgentInterceptor.beforeModel(call -> {
            String text = provider.apply(call);
            if (text == null || text.isBlank()) return call;
            return appendEphemeralTail(call, text);
        });
    }

    /**
     * Truncates oversized text tool outputs to {@code maxChars} using head+tail preservation so
     * custom {@code @Tool} or external MCP results cannot blow up the context window.
     */
    public static AgentInterceptor truncateToolOutput(int maxChars) {
        if (maxChars <= 0) throw new IllegalArgumentException("maxChars must be > 0");
        return AgentInterceptor.afterTool((call, result) -> {
            if (result == null || result.content().isEmpty()) return result;
            int totalChars = 0;
            for (Content block : result.content()) {
                if (block instanceof Content.Text t) totalChars += t.text().length();
            }
            if (totalChars <= maxChars) return result;
            List<Content> trimmed = new ArrayList<>(result.content().size());
            int remaining = maxChars;
            for (Content block : result.content()) {
                if (block instanceof Content.Text t) {
                    String text = t.text();
                    if (remaining <= 0) continue;
                    if (text.length() <= remaining) {
                        trimmed.add(t);
                        remaining -= text.length();
                    } else {
                        trimmed.add(Content.text(truncateMiddle(text, remaining)));
                        remaining = 0;
                    }
                } else {
                    trimmed.add(block);
                }
            }
            return new ToolResult(trimmed, result.isError(), result.terminating(), result.usage(), result.details());
        });
    }

    /**
     * Restorable counterpart to {@link #truncateToolOutput(int)}: persists oversized text tool
     * outputs via {@code offloader} and returns a head+tail preview plus the locator so the model
     * can inspect full details on demand.
     */
    public static AgentInterceptor offloadToolOutput(int maxChars, OutputOffloader offloader) {
        if (maxChars <= 0) throw new IllegalArgumentException("maxChars must be > 0");
        Objects.requireNonNull(offloader, "offloader");
        return AgentInterceptor.afterTool((call, result) -> {
            if (result == null || result.content().isEmpty()) return result;
            StringBuilder joined = new StringBuilder();
            int textBlocks = 0;
            for (Content block : result.content()) {
                if (block instanceof Content.Text t) {
                    if (textBlocks++ > 0) joined.append('\n');
                    joined.append(t.text());
                }
            }
            if (joined.length() <= maxChars) return result;
            String fullText = joined.toString();
            String marker;
            try {
                String locator = offloader.offload(call, fullText);
                marker = (locator != null && !locator.isBlank())
                        ? "\n... [offloaded " + fullText.length() + " chars to " + locator
                                + "; inspect specific sections if needed] ...\n"
                        : "\n... [truncated " + (fullText.length() - maxChars) + " chars] ...\n";
            } catch (Exception e) {
                marker = "\n... [truncated " + (fullText.length() - maxChars) + " chars; offload failed: "
                        + ToolBatch.messageOf(e) + "] ...\n";
            }
            List<Content> trimmed = new ArrayList<>(result.content().size());
            trimmed.add(Content.text(truncateMiddleWithMarker(fullText, maxChars, marker, true)));
            for (Content block : result.content()) {
                if (!(block instanceof Content.Text)) trimmed.add(block);
            }
            return new ToolResult(trimmed, result.isError(), result.terminating(), result.usage(), result.details());
        });
    }

    /**
     * Caches successful results of strictly {@code readOnly && idempotent} tools per session for
     * {@code ttl} (bounded LRU {@code maxEntries}), automatically evicting all cached entries for
     * the same session whenever any mutating (non-{@code readOnly}) tool executes.
     */
    public static AgentInterceptor cacheReadOnlyTools(Duration ttl, int maxEntries) {
        return cacheReadOnlyTools(ttl, maxEntries, (writeCall, cachedTool, cachedArgs) -> true);
    }

    /**
     * Caches successful results of strictly {@code readOnly && idempotent} tools per session for
     * {@code ttl}, using {@code invalidator} to selectively evict stale entries when a mutating
     * tool executes in the same session.
     */
    public static AgentInterceptor cacheReadOnlyTools(Duration ttl, int maxEntries, CacheInvalidator invalidator) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("ttl must be > 0");
        if (maxEntries < 1) throw new IllegalArgumentException("maxEntries must be >= 1");
        Objects.requireNonNull(invalidator, "invalidator");

        record CacheEntry(
                String sessionKey,
                String toolName,
                Map<String, Object> arguments,
                ToolResult result,
                long expiresAtNanos) {}

        long ttlNanos = ttl.toNanos();
        ReentrantLock lock = new ReentrantLock();
        Map<String, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                return size() > maxEntries;
            }
        };

        return AgentInterceptor.aroundTool((call, next) -> {
            AgentTool<?> tool = call.tool();
            String sessionKey = call.sessionId() == null ? "" : call.sessionId();
            boolean cacheable = tool != null
                    && tool.metadata().annotations().readOnly()
                    && tool.metadata().annotations().idempotent();
            if (cacheable) {
                String toolName = call.toolCall().name();
                String key = sessionKey + '\0' + toolName + '\0' + JsonCodec.write(call.arguments());
                long now = System.nanoTime();
                lock.lock();
                try {
                    CacheEntry hit = cache.get(key);
                    if (hit != null) {
                        if (now < hit.expiresAtNanos()) return hit.result();
                        cache.remove(key);
                    }
                } finally {
                    lock.unlock();
                }
                ToolResult result = next.proceed(call);
                if (result != null && !result.isError() && !result.terminating()) {
                    long expiresAt = System.nanoTime() + ttlNanos;
                    lock.lock();
                    try {
                        cache.put(key, new CacheEntry(sessionKey, toolName, call.arguments(), result, expiresAt));
                    } finally {
                        lock.unlock();
                    }
                }
                return result;
            }
            try {
                return next.proceed(call);
            } finally {
                lock.lock();
                try {
                    Iterator<CacheEntry> it = cache.values().iterator();
                    while (it.hasNext()) {
                        CacheEntry entry = it.next();
                        if (sessionKey.equals(entry.sessionKey())
                                && invalidator.shouldInvalidate(call, entry.toolName(), entry.arguments())) {
                            it.remove();
                        }
                    }
                } finally {
                    lock.unlock();
                }
            }
        });
    }

    /**
     * Guards against tool-call doom loops by short-circuiting any tool invoked more than
     * {@code maxRepeats} times with identical canonical arguments within the same run.
     */
    public static AgentInterceptor loopGuard(int maxRepeats) {
        if (maxRepeats < 1) throw new IllegalArgumentException("maxRepeats must be >= 1");
        RunScoped<ConcurrentHashMap<String, AtomicInteger>> perRun = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return perRun.runWith(new ConcurrentHashMap<>(), () -> next.proceed(call));
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                ConcurrentHashMap<String, AtomicInteger> counts = perRun.get();
                if (counts != null) {
                    String key = call.toolCall().name() + ":" + JsonCodec.write(call.arguments());
                    int seen = counts.computeIfAbsent(key, ignored -> new AtomicInteger())
                            .incrementAndGet();
                    if (seen > maxRepeats) {
                        return ToolResult.error("Loop guard triggered: tool \""
                                + call.toolCall().name()
                                + "\" was invoked "
                                + seen
                                + " times with identical arguments in this run. Try a different approach or conclude.");
                    }
                }
                return next.proceed(call);
            }
        };
    }

    /**
     * Runs {@code guard} concurrently with the agent run on a virtual thread (zero added latency
     * on safe inputs), cancelling in-flight model streams and blocking any non-{@code readOnly}
     * tool until the guard clears.
     */
    public static AgentInterceptor parallelGuard(InputGuard guard) {
        return parallelGuard(guard, true);
    }

    /**
     * Runs {@code guard} concurrently with the agent run on a virtual thread. If {@code guard}
     * returns a non-blank reason (or throws), the run is cancelled immediately and fails with
     * {@link JiException.Code#GUARDRAIL}. When {@code blockSideEffects} is {@code true}, any
     * mutating (non-{@code readOnly}) tool waits for the guard verdict before executing.
     */
    public static AgentInterceptor parallelGuard(InputGuard guard, boolean blockSideEffects) {
        Objects.requireNonNull(guard, "guard");
        record GuardState(CompletableFuture<String> verdict, AtomicReference<String> trippedReason) {}
        RunScoped<GuardState> activeGuard = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                CompletableFuture<String> verdict = new CompletableFuture<>();
                AtomicReference<String> tripped = new AtomicReference<>();
                Runnable unblockOnCancel = () -> verdict.complete(tripped.get());
                call.cancellation().onCancel(unblockOnCancel);
                Thread.ofVirtual().name("ji-guard").start(() -> {
                    try {
                        String reason = guard.check(call);
                        if (reason != null && !reason.isBlank()) {
                            tripped.compareAndSet(null, reason.trim());
                            call.cancellation().cancel();
                        }
                        verdict.complete(tripped.get());
                    } catch (VirtualMachineError vme) {
                        call.cancellation().cancel();
                        verdict.completeExceptionally(vme);
                        throw vme;
                    } catch (Throwable t) {
                        String reason = "Guardrail error: " + ToolBatch.messageOf(t);
                        tripped.compareAndSet(null, reason);
                        call.cancellation().cancel();
                        verdict.complete(tripped.get());
                    }
                });
                return activeGuard.runWith(new GuardState(verdict, tripped), () -> {
                    try {
                        AgentResponse response = next.proceed(call);
                        String reason = verdict.join();
                        if (reason != null && !reason.isBlank()) {
                            throw new JiException(JiException.Code.GUARDRAIL, reason);
                        }
                        call.cancellation().throwIfCancelled();
                        return response;
                    } catch (RuntimeException | Error err) {
                        if (err instanceof JiException ji && ji.is(JiException.Code.GUARDRAIL)) throw ji;
                        String reason = tripped.get();
                        if (reason != null && !reason.isBlank()) {
                            throw new JiException(JiException.Code.GUARDRAIL, reason, err);
                        }
                        throw err;
                    } finally {
                        call.cancellation().removeListener(unblockOnCancel);
                    }
                });
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                if (blockSideEffects) {
                    GuardState state = activeGuard.get();
                    boolean readOnly = call.tool() != null
                            && call.tool().metadata().annotations().readOnly();
                    if (state != null && !readOnly) {
                        String reason = state.verdict().join();
                        if (reason != null && !reason.isBlank()) {
                            call.cancellation().cancel();
                            throw new JiException(JiException.Code.GUARDRAIL, reason);
                        }
                        call.cancellation().throwIfCancelled();
                    }
                }
                return next.proceed(call);
            }
        };
    }

    /**
     * Stateful per-run tool sequence / FSM monitor. Tracks completed tool executions in the active
     * run and invokes {@code policy} before each tool call; any non-blank denial reason is returned
     * as a corrective {@link ToolResult#error} so the model can self-heal without aborting the run.
     */
    public static AgentInterceptor toolPolicy(ToolPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        RunScoped<CopyOnWriteArrayList<ToolRecord>> perRun = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return perRun.runWith(new CopyOnWriteArrayList<>(), () -> next.proceed(call));
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                CopyOnWriteArrayList<ToolRecord> history = perRun.get();
                List<ToolRecord> snapshot = history == null ? List.of() : List.copyOf(history);
                String denial = policy.check(snapshot, call);
                if (denial != null && !denial.isBlank()) {
                    return ToolResult.error(denial.trim());
                }
                ToolResult result = next.proceed(call);
                if (history != null) {
                    history.add(new ToolRecord(
                            call.toolCall().name(), call.arguments(), result != null && result.isError()));
                }
                return result;
            }
        };
    }

    /**
     * Convenience {@link #toolPolicy} enforcing that every tool in {@code prerequisiteTools} must
     * have completed without error earlier in the same run before {@code targetTool} may execute.
     */
    public static AgentInterceptor requireBefore(String targetTool, String... prerequisiteTools) {
        if (targetTool == null || targetTool.isBlank()) {
            throw new IllegalArgumentException("targetTool must not be blank");
        }
        if (prerequisiteTools == null || prerequisiteTools.length == 0) {
            throw new IllegalArgumentException("At least one prerequisite tool is required");
        }
        List<String> required = List.of(prerequisiteTools);
        return toolPolicy((completed, call) -> {
            if (!targetTool.equals(call.toolCall().name())) return null;
            Set<String> succeeded = new LinkedHashSet<>();
            for (ToolRecord rec : completed) {
                if (!rec.isError()) succeeded.add(rec.toolName());
            }
            List<String> missing =
                    required.stream().filter(req -> !succeeded.contains(req)).toList();
            if (missing.isEmpty()) return null;
            return "Prerequisite not satisfied before calling \""
                    + targetTool
                    + "\": call "
                    + missing
                    + " successfully first.";
        });
    }

    /**
     * Gracefully wraps up a run when {@code turn >= maxTurns} by removing tools for the final turn
     * and injecting an ephemeral wrap-up prompt instead of letting the run crash on {@code maxTurns}.
     */
    public static AgentInterceptor softLanding(int maxTurns) {
        return softLanding(maxTurns, null, DEFAULT_WRAP_UP_PROMPT);
    }

    /** Gracefully wraps up a run when reaching {@code maxTurns} or {@code softDeadline}. */
    public static AgentInterceptor softLanding(int maxTurns, Duration softDeadline) {
        return softLanding(maxTurns, softDeadline, DEFAULT_WRAP_UP_PROMPT);
    }

    /**
     * Gracefully wraps up a run when reaching {@code maxTurns} (if {@code > 0}) or
     * {@code softDeadline} (if non-null) by stripping tools, clearing {@code toolChoice}, and
     * appending an ephemeral {@code wrapUpPrompt} so the model synthesizes a final answer.
     */
    public static AgentInterceptor softLanding(int maxTurns, Duration softDeadline, String wrapUpPrompt) {
        if (maxTurns < 0) throw new IllegalArgumentException("maxTurns must be >= 0");
        if (softDeadline != null && (softDeadline.isNegative() || softDeadline.isZero())) {
            throw new IllegalArgumentException("softDeadline must be > 0");
        }
        if (maxTurns == 0 && softDeadline == null) {
            throw new IllegalArgumentException("At least one of maxTurns > 0 or softDeadline is required");
        }
        String prompt = (wrapUpPrompt == null || wrapUpPrompt.isBlank()) ? DEFAULT_WRAP_UP_PROMPT : wrapUpPrompt;
        RunScoped<Instant> runDeadline = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return runDeadline.runWith(
                        softDeadline != null ? Instant.now().plus(softDeadline) : null, () -> next.proceed(call));
            }

            @Override
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                Instant deadline = runDeadline.get();
                boolean turnReached = maxTurns > 0 && call.turn() >= maxTurns;
                boolean timeReached = deadline != null && !Instant.now().isBefore(deadline);
                if (!turnReached && !timeReached) return next.proceed(call);

                ModelCall updated = call.withTools(List.of());
                ChatOptions opts = updated.request().options();
                if (opts.toolChoice() != null) {
                    updated = updated.withRequest(updated.request()
                            .withOptions(opts.toBuilder().toolChoice(null).build()));
                }
                return next.proceed(appendEphemeralTail(updated, prompt));
            }
        };
    }

    /**
     * Escalates subsequent turns in the current run to {@code strongModel} after
     * {@code consecutiveErrorTurns} consecutive turns containing tool or assistant errors.
     */
    public static AgentInterceptor escalateModel(ChatModel strongModel, int consecutiveErrorTurns) {
        Objects.requireNonNull(strongModel, "strongModel");
        if (consecutiveErrorTurns < 1) throw new IllegalArgumentException("consecutiveErrorTurns must be >= 1");
        record EscalationState(AtomicInteger consecutiveErrors, AtomicBoolean escalated) {}
        RunScoped<EscalationState> perRun = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return perRun.runWith(
                        new EscalationState(new AtomicInteger(), new AtomicBoolean()), () -> next.proceed(call));
            }

            @Override
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                EscalationState state = perRun.get();
                if (state != null && state.escalated().get()) {
                    return next.proceed(call.withModel(strongModel));
                }
                return next.proceed(call);
            }

            @Override
            public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
                TurnOutcome outcome = next.proceed(call);
                EscalationState state = perRun.get();
                if (state != null && !state.escalated().get()) {
                    boolean hadError =
                            (outcome.assistant() != null && outcome.assistant().isError())
                                    || outcome.toolResults().stream().anyMatch(Message.ToolResult::isError);
                    if (hadError) {
                        if (state.consecutiveErrors().incrementAndGet() >= consecutiveErrorTurns) {
                            state.escalated().set(true);
                        }
                    } else if (!outcome.toolResults().isEmpty()) {
                        state.consecutiveErrors().set(0);
                    }
                }
                return outcome;
            }
        };
    }

    /**
     * Bounds the number of concurrently executing top-level tool invocations across parallel
     * batches and concurrent runs on a shared {@link Agent}, protecting downstream databases or
     * MCP servers. Nested calls ({@code ctx.callTool} / {@code agent.asTool}) reuse their parent's
     * permit so they never self-deadlock.
     */
    public static AgentInterceptor limitToolConcurrency(int maxConcurrent) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent must be >= 1");
        Semaphore permits = new Semaphore(maxConcurrent);
        return AgentInterceptor.aroundTool((call, next) -> {
            if (call.parentToolCallId() != null) return next.proceed(call);
            call.cancellation().throwIfCancelled();
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JiException(JiException.Code.ABORTED, "Interrupted waiting for tool concurrency permit", e);
            }
            try {
                call.cancellation().throwIfCancelled();
                return next.proceed(call);
            } finally {
                permits.release();
            }
        });
    }

    /**
     * Enforces a deterministic Gather → Act → Verify gate before an agent run concludes: whenever
     * a turn finishes with no tool calls, runs {@code verifier} and—if it returns non-blank
     * feedback—injects that diagnostic into the next turn up to {@code maxRetries} times.
     */
    public static AgentInterceptor verifyBeforeFinish(int maxRetries, Verifier verifier) {
        if (maxRetries < 1) throw new IllegalArgumentException("maxRetries must be >= 1");
        Objects.requireNonNull(verifier, "verifier");
        RunScoped<AtomicInteger> attempts = new RunScoped<>();
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                return attempts.runWith(new AtomicInteger(), () -> next.proceed(call));
            }

            @Override
            public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
                TurnOutcome outcome = next.proceed(call);
                if (outcome == null
                        || outcome.assistant() == null
                        || outcome.assistant().isError()
                        || !outcome.toolResults().isEmpty()
                        || outcome.action() != TurnOutcome.Action.DEFAULT) {
                    return outcome;
                }
                AtomicInteger counter = attempts.get();
                if (counter == null || counter.get() >= maxRetries) return outcome;
                String feedback;
                try {
                    feedback = verifier.verify(outcome);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable t) {
                    feedback = "Verification error: " + ToolBatch.messageOf(t);
                }
                if (feedback == null || feedback.isBlank()) return outcome;
                int attempt = counter.incrementAndGet();
                return outcome.continueWith("Verification failed (attempt "
                        + attempt
                        + "/"
                        + maxRetries
                        + "):\n"
                        + feedback.trim()
                        + "\nPlease fix the issues and verify before providing your final answer.");
            }
        };
    }

    private static final class RunScoped<S> {
        private final InheritableThreadLocal<S> local = new InheritableThreadLocal<>();

        S get() {
            return local.get();
        }

        <R> R runWith(S state, Supplier<R> action) {
            S previous = local.get();
            if (state != null) local.set(state);
            else local.remove();
            try {
                return action.get();
            } finally {
                if (previous != null) local.set(previous);
                else local.remove();
            }
        }
    }

    private static ModelCall appendEphemeralTail(ModelCall call, String text) {
        Context ctx = call.request().context();
        List<Message> existing = ctx.messages();
        List<Message> updated = new ArrayList<>(existing.size() + 1);
        updated.addAll(existing);
        updated.add(Message.user(text));
        return call.withRequest(call.request().withContext(ctx.withMessages(updated)));
    }

    private static String truncateMiddle(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        int removed = text.length() - maxChars;
        return truncateMiddleWithMarker(text, maxChars, "\n... [truncated " + removed + " chars] ...\n", false);
    }

    private static String truncateMiddleWithMarker(String text, int maxChars, String marker, boolean preserveMarker) {
        if (text.length() <= maxChars) return text;
        if (maxChars <= marker.length() + 8) {
            String head = text.substring(0, Math.min(text.length(), Math.max(0, maxChars)));
            return preserveMarker ? head + marker : head;
        }
        int keep = maxChars - marker.length();
        int head = (int) Math.ceil(keep * 0.6);
        int tail = keep - head;
        return text.substring(0, head) + marker + text.substring(text.length() - tail);
    }
}
