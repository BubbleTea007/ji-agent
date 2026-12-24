package io.github.bubbletea007.ji.middleware;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.ToolResult;

/**
 * Composable, zero-dependency runtime {@link AgentInterceptor} middleware for context engineering,
 * safety guardrails, caching, budget soft-landing, verification, and model routing.
 *
 * <p>Built strictly on {@code ji.core}'s public API (zero package-private backdoors) and stores all
 * per-run state inside {@link RunContext} rather than {@link ThreadLocal}.
 */
public final class Interceptors {

    private static final String DEFAULT_SOFT_LANDING_PROMPT =
            "Budget limit reached. Do not call any further tools. Synthesize the best possible final answer "
                    + "from the information already gathered, clearly noting any remaining gaps.";

    private Interceptors() {}

    /** Persists oversized text tool output externally and returns a concise reference locator. */
    @FunctionalInterface
    public interface OutputOffloader {
        String offload(AgentInterceptor.ToolCall call, String fullText) throws Exception;
    }

    /** Asynchronous input safety check returning {@code null}/blank when safe or a violation reason. */
    @FunctionalInterface
    public interface InputGuard {
        String check(AgentInterceptor.RunCall call) throws Exception;
    }

    /**
     * Truncates oversized {@link Content.Text} blocks in tool results (head + tail) while preserving
     * non-text blocks such as images.
     */
    public static AgentInterceptor truncateToolOutput(int maxChars) {
        if (maxChars < 32) throw new IllegalArgumentException("maxChars must be >= 32");
        return AgentInterceptor.afterTool(
                (call, result) -> rewriteOversizedText(result, maxChars, text -> truncateMiddle(text, maxChars)));
    }

    /**
     * Offloads oversized {@link Content.Text} tool outputs via {@code offloader} and replaces them
     * with a compact preview containing the returned locator. Falls back to head/tail truncation if
     * offloading fails.
     */
    public static AgentInterceptor offloadToolOutput(int maxChars, OutputOffloader offloader) {
        if (maxChars < 32) throw new IllegalArgumentException("maxChars must be >= 32");
        Objects.requireNonNull(offloader, "offloader");
        return AgentInterceptor.afterTool((call, result) -> rewriteOversizedText(result, maxChars, text -> {
            try {
                String locator = offloader.offload(call, text);
                String marker = "\n... [offloaded " + text.length() + " chars to " + locator + "] ...\n";
                return truncateMiddleWithMarker(text, maxChars, marker);
            } catch (Exception e) {
                call.reportError(e);
                return truncateMiddle(text, maxChars);
            }
        }));
    }

    /**
     * Appends an ephemeral user context message at the tail of each model request without mutating
     * the static system prompt (preserving KV-cache prefix hits) or persisting into session history.
     */
    public static AgentInterceptor dynamicContext(Function<AgentInterceptor.ModelCall, String> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        return AgentInterceptor.beforeModel(call -> {
            String note = supplier.apply(call);
            if (note == null || note.isBlank()) return call;
            List<Message> updated = new ArrayList<>(call.request().prompt().messages());
            updated.add(Message.user(note));
            return call.withRequest(
                    call.request().withPrompt(call.request().prompt().withMessages(updated)));
        });
    }

    /**
     * Runs an asynchronous {@link InputGuard} in parallel with model inference, blocking tools
     * except read-only tools until the guard clears, and aborting the run with
     * {@link JiException.Code#GUARDRAIL} on violation.
     */
    public static AgentInterceptor parallelGuard(InputGuard guard) {
        return parallelGuard(
                guard,
                call -> call.tool() != null
                        && call.tool().metadata().annotations().readOnly());
    }

    /**
     * Runs an asynchronous {@link InputGuard} in parallel with model inference, blocking tools
     * that do not match {@code exempt} until the guard clears, and aborting the run with
     * {@link JiException.Code#GUARDRAIL} on violation.
     */
    public static AgentInterceptor parallelGuard(InputGuard guard, Predicate<AgentInterceptor.ToolCall> exempt) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(exempt, "exempt");
        RunContext.Key<CompletableFuture<String>> key = RunContext.Key.local("ji.parallelGuard");
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                CompletableFuture<String> verdict = new CompletableFuture<>();
                call.context().set(key, verdict);
                Object guardLock = new Object();
                Thread[] guardThread = new Thread[1];
                boolean[] cancelledBeforeStart = {false};
                boolean[] inline = {false};
                Runnable guardTask = () -> {
                    synchronized (guardLock) {
                        if (cancelledBeforeStart[0]) return;
                        guardThread[0] = Thread.currentThread();
                    }
                    try {
                        String violation = guard.check(call);
                        String trimmed = (violation == null || violation.isBlank()) ? null : violation.trim();
                        verdict.complete(trimmed);
                        if (trimmed != null) call.cancellation().cancel();
                    } catch (Exception e) {
                        if (call.cancellation().isCancelled()) {
                            verdict.complete(null);
                            return;
                        }
                        String reason = "Input guard failed: " + messageOf(e);
                        verdict.complete(reason);
                        call.cancellation().cancel();
                    } finally {
                        synchronized (guardLock) {
                            guardThread[0] = null;
                        }
                        if (!inline[0]) Thread.interrupted();
                    }
                };
                try {
                    call.agent().executor().execute(guardTask);
                } catch (RejectedExecutionException rejected) {
                    inline[0] = true;
                    guardTask.run();
                }
                if (inline[0]) {
                    throwIfTripped(verdict.getNow(null));
                }
                try {
                    AgentResponse response = next.proceed(call);
                    throwIfTripped(awaitVerdict(verdict, call.cancellation()));
                    return response;
                } catch (RuntimeException e) {
                    if (verdict.isDone()) throwIfTripped(verdict.getNow(null));
                    throw e;
                } finally {
                    if (!verdict.isDone()) {
                        synchronized (guardLock) {
                            cancelledBeforeStart[0] = true;
                            if (guardThread[0] != null) guardThread[0].interrupt();
                        }
                    }
                }
            }

            @Override
            public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                CompletableFuture<String> verdict = call.context().get(key);
                if (verdict != null) {
                    boolean isExempt = exempt.test(call);
                    if (!isExempt) {
                        throwIfTripped(awaitVerdict(verdict, call.cancellation()));
                    } else if (verdict.isDone()) {
                        throwIfTripped(verdict.getNow(null));
                    }
                }
                return next.proceed(call);
            }

            private static String awaitVerdict(CompletableFuture<String> verdict, CancellationToken cancel) {
                if (verdict.isDone()) return verdict.getNow(null);
                try {
                    return cancel.await(verdict);
                } catch (JiException e) {
                    if (verdict.isDone() && !verdict.isCompletedExceptionally()) {
                        return verdict.getNow(null);
                    }
                    throw e;
                }
            }

            private static void throwIfTripped(String reason) {
                if (reason != null && !reason.isBlank()) {
                    throw new JiException(JiException.Code.GUARDRAIL, "Guardrail triggered: " + reason);
                }
            }
        };
    }

    /**
     * Short-circuits repeated identical {@code (toolName, arguments)} calls within a run after
     * {@code maxRepeats} executions, guiding the model out of retry loops.
     */
    public static AgentInterceptor loopGuard(int maxRepeats) {
        if (maxRepeats < 1) throw new IllegalArgumentException("maxRepeats must be >= 1");
        RunContext.Key<ConcurrentHashMap<String, AtomicInteger>> key = RunContext.Key.local("ji.loopGuard");
        return AgentInterceptor.guardTool(call -> {
            var counts = call.context().computeIfAbsent(key, ConcurrentHashMap::new);
            String sig = call.toolCall().name() + "|" + JsonCodec.writeCanonical(call.arguments());
            int seen =
                    counts.computeIfAbsent(sig, ignored -> new AtomicInteger()).incrementAndGet();
            if (seen > maxRepeats) {
                return ToolResult.error("Loop guard triggered: tool \""
                        + call.toolCall().name()
                        + "\" was called "
                        + seen
                        + " times with identical arguments. Try a different approach or summarize what you have.");
            }
            return null;
        });
    }

    /**
     * Caches successful plain ({@link ToolResult.Effect.None}) results of pure read-only tools
     * ({@code readOnly && idempotent && !openWorld}) per session with bounded LRU eviction and TTL
     * expiration, automatically invalidating that session's cache whenever any non-cacheable tool
     * runs.
     */
    public static AgentInterceptor cacheReadOnlyTools(Duration ttl, int maxEntries) {
        return cacheReadOnlyTools(ttl, maxEntries, call -> {
            if (call.tool() == null) return false;
            var a = call.tool().metadata().annotations();
            return a.readOnly() && a.idempotent() && !a.openWorld();
        });
    }

    /**
     * Caches successful plain ({@link ToolResult.Effect.None}) results of tools matching
     * {@code cacheable} per session with bounded LRU eviction and TTL expiration, invalidating that
     * session's cache whenever any non-cacheable tool runs.
     */
    public static AgentInterceptor cacheReadOnlyTools(
            Duration ttl, int maxEntries, Predicate<AgentInterceptor.ToolCall> cacheable) {
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(cacheable, "cacheable");
        if (ttl.isZero() || ttl.isNegative()) throw new IllegalArgumentException("ttl must be positive");
        if (maxEntries < 1) throw new IllegalArgumentException("maxEntries must be >= 1");
        record CachedEntry(ToolResult result, long expiresAtNanos) {}
        record CacheKey(String sessionScope, String toolName, String argsJson) {}

        ReentrantLock lock = new ReentrantLock();
        long ttlNanos = ttl.toNanos();
        RunContext.Key<String> ephemeralScopeKey = RunContext.Key.local("ji.cache.scope");
        int maxGenEntries = Math.max(64, maxEntries * 4);
        LinkedHashMap<String, Long> invalidationGen = new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > maxGenEntries;
            }
        };
        LinkedHashMap<CacheKey, CachedEntry> lru = new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, CachedEntry> eldest) {
                return size() > maxEntries;
            }
        };

        return AgentInterceptor.aroundTool((call, next) -> {
            String scope = call.sessionId() != null
                    ? call.sessionId()
                    : call.context().computeIfAbsent(ephemeralScopeKey, () -> "ephemeral:" + UUID.randomUUID());
            boolean isCacheable = cacheable.test(call);
            if (!isCacheable) {
                lock.lock();
                try {
                    invalidationGen.merge(scope, 1L, Long::sum);
                    Iterator<Map.Entry<CacheKey, CachedEntry>> it =
                            lru.entrySet().iterator();
                    while (it.hasNext()) {
                        if (it.next().getKey().sessionScope().equals(scope)) it.remove();
                    }
                } finally {
                    lock.unlock();
                }
                return next.proceed(call);
            }
            CacheKey cacheKey = new CacheKey(scope, call.toolCall().name(), JsonCodec.writeCanonical(call.arguments()));
            long now = System.nanoTime();
            long genBefore;
            lock.lock();
            try {
                genBefore = invalidationGen.getOrDefault(scope, 0L);
                CachedEntry hit = lru.get(cacheKey);
                if (hit != null && hit.expiresAtNanos() > now) return hit.result();
                if (hit != null) lru.remove(cacheKey);
            } finally {
                lock.unlock();
            }
            ToolResult result = next.proceed(call);
            if (result != null && !result.isError() && result.effect() instanceof ToolResult.Effect.None) {
                lock.lock();
                try {
                    if (invalidationGen.getOrDefault(scope, 0L) == genBefore) {
                        lru.put(cacheKey, new CachedEntry(result, System.nanoTime() + ttlNanos));
                    }
                } finally {
                    lock.unlock();
                }
            }
            return result;
        });
    }

    /**
     * Enforces a custom tool execution policy evaluated against the set of tool names that have
     * already succeeded in the current run.
     */
    public static AgentInterceptor toolPolicy(
            BiPredicate<AgentInterceptor.ToolCall, Set<String>> allow, String rejectionMessage) {
        Objects.requireNonNull(allow, "allow");
        String fallback = (rejectionMessage == null || rejectionMessage.isBlank())
                ? "Tool policy rejected call"
                : rejectionMessage;
        RunContext.Key<Set<String>> key = RunContext.Key.local("ji.toolPolicy");
        return AgentInterceptor.aroundTool((call, next) -> {
            if (call.tool() != null && call.tool().isSynthetic()) {
                return next.proceed(call);
            }
            Set<String> completed = call.context().computeIfAbsent(key, ConcurrentHashMap::newKeySet);
            if (!allow.test(call, Set.copyOf(completed))) {
                return ToolResult.error(fallback);
            }
            ToolResult result = next.proceed(call);
            if (result != null && !result.isError() && result.effect() instanceof ToolResult.Effect.None) {
                completed.add(call.toolCall().name());
            }
            return result;
        });
    }

    /** Requires all {@code requiredPriorTools} to succeed in the current run before {@code toolName} may run. */
    public static AgentInterceptor requireBefore(String toolName, String... requiredPriorTools) {
        Objects.requireNonNull(toolName, "toolName");
        List<String> reqs = requiredPriorTools == null ? List.of() : List.of(requiredPriorTools);
        return toolPolicy(
                (call, completed) -> !toolName.equals(call.toolCall().name()) || completed.containsAll(reqs),
                "Prerequisite not satisfied: call " + reqs + " successfully before invoking \"" + toolName + "\".");
    }

    /** Gracefully strips tools on the budget turn and asks the model to synthesize a final answer. */
    public static AgentInterceptor softLanding(int turnBudget) {
        return softLanding(turnBudget, null, DEFAULT_SOFT_LANDING_PROMPT);
    }

    public static AgentInterceptor softLanding(int turnBudget, Duration timeBudget) {
        return softLanding(turnBudget, timeBudget, DEFAULT_SOFT_LANDING_PROMPT);
    }

    public static AgentInterceptor softLanding(int turnBudget, Duration timeBudget, String wrapUpPrompt) {
        if (turnBudget < 0) throw new IllegalArgumentException("turnBudget must be >= 0");
        if (timeBudget != null && (timeBudget.isZero() || timeBudget.isNegative())) {
            throw new IllegalArgumentException("timeBudget must be positive");
        }
        String prompt = (wrapUpPrompt == null || wrapUpPrompt.isBlank()) ? DEFAULT_SOFT_LANDING_PROMPT : wrapUpPrompt;
        RunContext.Key<Long> startKey = RunContext.Key.local("ji.softLanding.startNanos");
        return new AgentInterceptor() {
            @Override
            public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
                call.context().set(startKey, System.nanoTime());
                return next.proceed(call);
            }

            @Override
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                boolean turnHit = turnBudget > 0 && call.turn() >= turnBudget;
                Long started = call.context().get(startKey);
                boolean timeHit =
                        timeBudget != null && started != null && (System.nanoTime() - started) >= timeBudget.toNanos();
                if (!turnHit && !timeHit) return next.proceed(call);
                List<Message> updated = new ArrayList<>(call.request().prompt().messages());
                updated.add(Message.user(prompt));
                List<AgentTool<?>> preserved =
                        call.tools().stream().filter(AgentTool::isSynthetic).toList();
                ModelCall landed = call.withTools(preserved);
                landed = landed.withRequest(
                        landed.request().withPrompt(landed.request().prompt().withMessages(updated)));
                return next.proceed(landed);
            }
        };
    }

    /**
     * Automatically escalates to {@code strongerModel} for the remainder of the run once
     * {@code consecutiveErrorTurns} consecutive turns produce tool errors.
     */
    public static AgentInterceptor escalateModel(ChatModel strongerModel, int consecutiveErrorTurns) {
        Objects.requireNonNull(strongerModel, "strongerModel");
        if (consecutiveErrorTurns < 1) throw new IllegalArgumentException("consecutiveErrorTurns must be >= 1");
        record State(AtomicInteger consecutiveErrors, AtomicBoolean escalated) {}
        RunContext.Key<State> key = RunContext.Key.local("ji.escalateModel");
        return new AgentInterceptor() {
            @Override
            public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
                State state =
                        call.context().computeIfAbsent(key, () -> new State(new AtomicInteger(), new AtomicBoolean()));
                return next.proceed(state.escalated().get() ? call.withModel(strongerModel) : call);
            }

            @Override
            public TurnOutcome interceptTurn(TurnCall call, Chain<TurnCall, TurnOutcome> next) {
                TurnOutcome outcome = next.proceed(call);
                State state =
                        call.context().computeIfAbsent(key, () -> new State(new AtomicInteger(), new AtomicBoolean()));
                boolean hadError = outcome.toolResults().stream().anyMatch(Message.ToolResult::isError);
                if (hadError) {
                    if (state.consecutiveErrors().incrementAndGet() >= consecutiveErrorTurns) {
                        state.escalated().set(true);
                    }
                } else {
                    state.consecutiveErrors().set(0);
                }
                return outcome;
            }
        };
    }

    /**
     * Runs a verification callback before accepting a terminal assistant reply; when {@code verifier}
     * returns non-blank feedback (up to {@code maxRetries} times), forces another turn with that feedback.
     */
    public static AgentInterceptor verifyBeforeFinish(
            int maxRetries, Function<AgentInterceptor.TurnOutcome, String> verifier) {
        if (maxRetries < 1) throw new IllegalArgumentException("maxRetries must be >= 1");
        Objects.requireNonNull(verifier, "verifier");
        RunContext.Key<AtomicInteger> key = RunContext.Key.local("ji.verifyBeforeFinish");
        return AgentInterceptor.afterTurn((call, outcome) -> {
            if (outcome.action() == AgentInterceptor.TurnOutcome.Action.CONTINUE) return outcome;
            if (!outcome.toolResults().isEmpty()) return outcome;
            if (outcome.assistant() == null || outcome.assistant().stopReason() != StopReason.STOP) return outcome;
            AtomicInteger attempts = call.context().computeIfAbsent(key, AtomicInteger::new);
            if (attempts.get() >= maxRetries) return outcome;
            String feedback = verifier.apply(outcome);
            if (feedback == null || feedback.isBlank()) return outcome;
            attempts.incrementAndGet();
            return outcome.continueWith(feedback);
        });
    }

    /**
     * Caps concurrent top-level tool executions across threads/sessions using a {@link Semaphore}.
     * Nested tool calls ({@code parentToolCallId != null}) bypass acquisition to prevent self-deadlock.
     */
    public static AgentInterceptor limitToolConcurrency(int maxConcurrent) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent must be >= 1");
        Semaphore permits = new Semaphore(maxConcurrent);
        return AgentInterceptor.aroundTool((call, next) -> {
            if (call.parentToolCallId() != null) return next.proceed(call);
            CancellationToken cancel = call.cancellation();
            cancel.throwIfCancelled();
            boolean[] acquired = {false};
            try {
                cancel.runInterruptibly(() -> {
                    permits.acquire();
                    acquired[0] = true;
                    return null;
                });
                cancel.throwIfCancelled();
                return next.proceed(call);
            } finally {
                if (acquired[0]) permits.release();
            }
        });
    }

    /** Truncates {@code text} in the middle (keeping 2/3 head + 1/3 tail) within {@code maxChars}. */
    public static String truncateMiddle(String text, int maxChars) {
        if (text == null) return "";
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        int dropped = Math.max(1, text.length() - maxChars);
        String marker = "\n... [truncated " + dropped + " chars] ...\n";
        return truncateMiddleWithMarker(text, maxChars, marker);
    }

    private static ToolResult rewriteOversizedText(
            ToolResult result, int maxChars, Function<String, String> transform) {
        if (result == null || result.content().isEmpty()) return result;
        boolean changed = false;
        List<Content> rewritten = new ArrayList<>(result.content().size());
        for (Content block : result.content()) {
            if (block instanceof Content.Text(String text) && text.length() > maxChars) {
                rewritten.add(Content.text(transform.apply(text)));
                changed = true;
            } else {
                rewritten.add(block);
            }
        }
        return changed
                ? new ToolResult(rewritten, result.isError(), result.effect(), result.usage(), result.details())
                : result;
    }

    static String truncateMiddleWithMarker(String text, int maxChars, String marker) {
        if (text == null) return "";
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        if (marker.length() >= maxChars) return marker.substring(0, maxChars);
        int keep = maxChars - marker.length();
        int head = (keep * 2) / 3;
        int tail = keep - head;
        if (head > 0 && head < text.length() && Character.isHighSurrogate(text.charAt(head - 1))) {
            head--;
        }
        int tailStart = text.length() - tail;
        if (tailStart > 0 && tailStart < text.length() && Character.isLowSurrogate(text.charAt(tailStart))) {
            tailStart++;
        }
        return text.substring(0, head) + marker + text.substring(tailStart);
    }

    private static String messageOf(Throwable t) {
        String m = t.getMessage();
        return m != null && !m.isBlank() ? m : t.getClass().getSimpleName();
    }
}
