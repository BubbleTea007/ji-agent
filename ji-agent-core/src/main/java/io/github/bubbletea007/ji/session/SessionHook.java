package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;

/**
 * Stack-scoped around-interceptor for {@link SessionManager} operations (compact, tree navigate,
 * fork, reset), unified with {@link io.github.bubbletea007.ji.ai.ProviderHook} and
 * {@link io.github.bubbletea007.ji.core.AgentInterceptor}.
 *
 * <p>For automatic compaction, {@link #interceptCompact} runs <em>before</em> the default LLM
 * summarizer ({@link CompactCall#compaction()} is {@code null} unless supplied manually or by an
 * upstream hook), so vetoing or overriding avoids unnecessary summarizer calls.
 */
public interface SessionHook {

    @FunctionalInterface
    interface Chain<C, R> {
        R proceed(C call);
    }

    @FunctionalInterface
    interface Invoker<C, R> {
        R invoke(SessionHook hook, C call, Chain<C, R> next);
    }

    record CompactCall(
            String sessionId, Compaction.Request request, Compaction compaction, List<SessionEntry> branchEntries) {
        public CompactCall {
            request = request == null ? Compaction.Request.manual(null) : request;
            branchEntries = branchEntries == null ? List.of() : List.copyOf(branchEntries);
        }

        public CompactCall withCompaction(Compaction compaction) {
            return new CompactCall(sessionId, request, Objects.requireNonNull(compaction, "compaction"), branchEntries);
        }
    }

    record NavigateCall(
            AgentSession session,
            String oldLeafId,
            String targetEntryId,
            String summary,
            Usage usage,
            Map<String, Object> details,
            String label) {
        public NavigateCall {
            details = JsonCodec.deepCopyMap(details);
        }

        public NavigateCall withSummary(String summary, Usage usage) {
            return new NavigateCall(session, oldLeafId, targetEntryId, summary, usage, details, label);
        }

        public NavigateCall withDetails(Map<String, Object> details) {
            return new NavigateCall(session, oldLeafId, targetEntryId, summary, usage, details, label);
        }

        public NavigateCall withLabel(String label) {
            return new NavigateCall(session, oldLeafId, targetEntryId, summary, usage, details, label);
        }
    }

    record ForkCall(AgentSession source, String fromEntryId, String targetSessionId) {}

    record ResetCall(String sessionId) {}

    /** Return {@link Optional#empty()} without calling {@code next} to veto compaction. */
    default Optional<List<Message>> interceptCompact(
            CompactCall call, Chain<CompactCall, Optional<List<Message>>> next) {
        return next.proceed(call);
    }

    /** Return {@code false} without calling {@code next} to veto navigation. */
    default boolean interceptNavigate(NavigateCall call, Chain<NavigateCall, Boolean> next) {
        return next.proceed(call);
    }

    /** Return {@code null} or throw without calling {@code next} to veto fork. */
    default AgentSession interceptFork(ForkCall call, Chain<ForkCall, AgentSession> next) {
        return next.proceed(call);
    }

    /** Return {@code false} without calling {@code next} to veto reset. */
    default boolean interceptReset(ResetCall call, Chain<ResetCall, Boolean> next) {
        return next.proceed(call);
    }

    /** Composes {@code this} (outer) around {@code after} (inner) across all four stages. */
    default SessionHook andThen(SessionHook after) {
        Objects.requireNonNull(after, "after");
        SessionHook outer = this;
        return new SessionHook() {
            @Override
            public Optional<List<Message>> interceptCompact(
                    CompactCall call, Chain<CompactCall, Optional<List<Message>>> next) {
                return outer.interceptCompact(call, c -> after.interceptCompact(c, next));
            }

            @Override
            public boolean interceptNavigate(NavigateCall call, Chain<NavigateCall, Boolean> next) {
                return outer.interceptNavigate(call, c -> after.interceptNavigate(c, next));
            }

            @Override
            public AgentSession interceptFork(ForkCall call, Chain<ForkCall, AgentSession> next) {
                return outer.interceptFork(call, c -> after.interceptFork(c, next));
            }

            @Override
            public boolean interceptReset(ResetCall call, Chain<ResetCall, Boolean> next) {
                return outer.interceptReset(call, c -> after.interceptReset(c, next));
            }
        };
    }

    static SessionHook onCompact(
            BiFunction<CompactCall, Chain<CompactCall, Optional<List<Message>>>, Optional<List<Message>>> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionHook() {
            @Override
            public Optional<List<Message>> interceptCompact(
                    CompactCall call, Chain<CompactCall, Optional<List<Message>>> next) {
                Optional<List<Message>> result = fn.apply(call, next);
                return result != null ? result : Optional.empty();
            }
        };
    }

    static SessionHook onNavigate(BiFunction<NavigateCall, Chain<NavigateCall, Boolean>, Boolean> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionHook() {
            @Override
            public boolean interceptNavigate(NavigateCall call, Chain<NavigateCall, Boolean> next) {
                return Boolean.TRUE.equals(fn.apply(call, next));
            }
        };
    }

    static SessionHook onFork(BiFunction<ForkCall, Chain<ForkCall, AgentSession>, AgentSession> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionHook() {
            @Override
            public AgentSession interceptFork(ForkCall call, Chain<ForkCall, AgentSession> next) {
                return fn.apply(call, next);
            }
        };
    }

    static SessionHook onReset(BiFunction<ResetCall, Chain<ResetCall, Boolean>, Boolean> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionHook() {
            @Override
            public boolean interceptReset(ResetCall call, Chain<ResetCall, Boolean> next) {
                return Boolean.TRUE.equals(fn.apply(call, next));
            }
        };
    }

    static <C, R> Chain<C, R> chain(List<SessionHook> hooks, Invoker<C, R> invoker, Chain<C, R> terminal) {
        Chain<C, R> cur = terminal;
        for (int i = hooks.size() - 1; i >= 0; i--) {
            SessionHook hook = hooks.get(i);
            Chain<C, R> next = cur;
            cur = call -> invoker.invoke(hook, call, next);
        }
        return cur;
    }
}
