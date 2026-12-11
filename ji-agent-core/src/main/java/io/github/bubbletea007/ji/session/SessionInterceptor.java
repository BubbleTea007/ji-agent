package io.github.bubbletea007.ji.session;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;

/**
 * Stack-scoped around-interceptor for {@link SessionManager} operations (compact, tree navigate,
 * fork, reset), backed by the shared {@link Chain} primitive.
 */
public interface SessionInterceptor {

    final class CompactCall {
        private final String sessionId;
        private final Compaction.Request request;
        private final Compaction compaction;
        private final List<SessionEntry> branchEntries;

        CompactCall(
                String sessionId, Compaction.Request request, Compaction compaction, List<SessionEntry> branchEntries) {
            this.sessionId = sessionId;
            this.request = request == null ? Compaction.Request.manual(null) : request;
            this.compaction = compaction;
            this.branchEntries = branchEntries == null ? List.of() : List.copyOf(branchEntries);
        }

        public String sessionId() {
            return sessionId;
        }

        public Compaction.Request request() {
            return request;
        }

        public Compaction compaction() {
            return compaction;
        }

        public List<SessionEntry> branchEntries() {
            return branchEntries;
        }

        public CompactCall withCompaction(Compaction compaction) {
            return new CompactCall(sessionId, request, Objects.requireNonNull(compaction, "compaction"), branchEntries);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CompactCall other)) return false;
            return Objects.equals(sessionId, other.sessionId)
                    && Objects.equals(request, other.request)
                    && Objects.equals(compaction, other.compaction)
                    && Objects.equals(branchEntries, other.branchEntries);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, request, compaction, branchEntries);
        }

        @Override
        public String toString() {
            return "CompactCall[sessionId=" + sessionId + ", request=" + request + ", compaction=" + compaction
                    + ", branchEntries=" + branchEntries + "]";
        }
    }

    final class NavigateCall {
        private final AgentSession session;
        private final String oldLeafId;
        private final String targetEntryId;
        private final String summary;
        private final Usage usage;
        private final Map<String, Object> details;
        private final String label;

        NavigateCall(
                AgentSession session,
                String oldLeafId,
                String targetEntryId,
                String summary,
                Usage usage,
                Map<String, Object> details,
                String label) {
            this.session = session;
            this.oldLeafId = oldLeafId;
            this.targetEntryId = targetEntryId;
            this.summary = summary;
            this.usage = usage;
            this.details = JsonCodec.deepCopyMap(details);
            this.label = label;
        }

        public AgentSession session() {
            return session;
        }

        public String oldLeafId() {
            return oldLeafId;
        }

        public String targetEntryId() {
            return targetEntryId;
        }

        public String summary() {
            return summary;
        }

        public Usage usage() {
            return usage;
        }

        public Map<String, Object> details() {
            return details;
        }

        public String label() {
            return label;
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

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof NavigateCall other)) return false;
            return Objects.equals(session, other.session)
                    && Objects.equals(oldLeafId, other.oldLeafId)
                    && Objects.equals(targetEntryId, other.targetEntryId)
                    && Objects.equals(summary, other.summary)
                    && Objects.equals(usage, other.usage)
                    && Objects.equals(details, other.details)
                    && Objects.equals(label, other.label);
        }

        @Override
        public int hashCode() {
            return Objects.hash(session, oldLeafId, targetEntryId, summary, usage, details, label);
        }

        @Override
        public String toString() {
            return "NavigateCall[session=" + session + ", oldLeafId=" + oldLeafId + ", targetEntryId="
                    + targetEntryId + ", summary=" + summary + ", usage=" + usage + ", details=" + details
                    + ", label=" + label + "]";
        }
    }

    final class ForkCall {
        private final AgentSession source;
        private final String fromEntryId;
        private final String targetSessionId;

        ForkCall(AgentSession source, String fromEntryId, String targetSessionId) {
            this.source = source;
            this.fromEntryId = fromEntryId;
            this.targetSessionId = targetSessionId;
        }

        public AgentSession source() {
            return source;
        }

        public String fromEntryId() {
            return fromEntryId;
        }

        public String targetSessionId() {
            return targetSessionId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ForkCall other)) return false;
            return Objects.equals(source, other.source)
                    && Objects.equals(fromEntryId, other.fromEntryId)
                    && Objects.equals(targetSessionId, other.targetSessionId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(source, fromEntryId, targetSessionId);
        }

        @Override
        public String toString() {
            return "ForkCall[source=" + source + ", fromEntryId=" + fromEntryId + ", targetSessionId=" + targetSessionId
                    + "]";
        }
    }

    final class ResetCall {
        private final String sessionId;

        ResetCall(String sessionId) {
            this.sessionId = sessionId;
        }

        public String sessionId() {
            return sessionId;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof ResetCall other && Objects.equals(sessionId, other.sessionId));
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId);
        }

        @Override
        public String toString() {
            return "ResetCall[sessionId=" + sessionId + "]";
        }
    }

    default Optional<List<Message>> interceptCompact(
            CompactCall call, Chain<CompactCall, Optional<List<Message>>> next) {
        return next.proceed(call);
    }

    default boolean interceptNavigate(NavigateCall call, Chain<NavigateCall, Boolean> next) {
        return next.proceed(call);
    }

    default AgentSession interceptFork(ForkCall call, Chain<ForkCall, AgentSession> next) {
        return next.proceed(call);
    }

    default boolean interceptReset(ResetCall call, Chain<ResetCall, Boolean> next) {
        return next.proceed(call);
    }

    default SessionInterceptor andThen(SessionInterceptor after) {
        Objects.requireNonNull(after, "after");
        SessionInterceptor outer = this;
        return new SessionInterceptor() {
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

    static SessionInterceptor aroundCompact(
            BiFunction<CompactCall, Chain<CompactCall, Optional<List<Message>>>, Optional<List<Message>>> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionInterceptor() {
            @Override
            public Optional<List<Message>> interceptCompact(
                    CompactCall call, Chain<CompactCall, Optional<List<Message>>> next) {
                Optional<List<Message>> result = fn.apply(call, next);
                return result != null ? result : Optional.empty();
            }
        };
    }

    static SessionInterceptor aroundNavigate(BiFunction<NavigateCall, Chain<NavigateCall, Boolean>, Boolean> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionInterceptor() {
            @Override
            public boolean interceptNavigate(NavigateCall call, Chain<NavigateCall, Boolean> next) {
                return Boolean.TRUE.equals(fn.apply(call, next));
            }
        };
    }

    static SessionInterceptor aroundFork(BiFunction<ForkCall, Chain<ForkCall, AgentSession>, AgentSession> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionInterceptor() {
            @Override
            public AgentSession interceptFork(ForkCall call, Chain<ForkCall, AgentSession> next) {
                return fn.apply(call, next);
            }
        };
    }

    static SessionInterceptor aroundReset(BiFunction<ResetCall, Chain<ResetCall, Boolean>, Boolean> fn) {
        Objects.requireNonNull(fn, "fn");
        return new SessionInterceptor() {
            @Override
            public boolean interceptReset(ResetCall call, Chain<ResetCall, Boolean> next) {
                return Boolean.TRUE.equals(fn.apply(call, next));
            }
        };
    }
}
