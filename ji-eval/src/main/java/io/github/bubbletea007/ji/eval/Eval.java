package io.github.bubbletea007.ji.eval;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentRunner;
import io.github.bubbletea007.ji.core.AgentSession;

/**
 * Lightweight, JUnit-agnostic agent evaluation suite runner executing datasets concurrently on
 * Java 21 virtual threads and producing structured {@link Report}s suitable for CI deployment gates.
 */
public final class Eval {
    private Eval() {}

    public static SuiteBuilder suite(String name) {
        return new SuiteBuilder(name);
    }

    /**
     * Single immutable evaluation test case supporting text or multimodal {@link Message.User}
     * inputs and optional prior conversation {@code history}.
     */
    public record Case(
            String name,
            List<Message> history,
            Message.User input,
            String expected,
            Map<String, Object> metadata,
            List<Grader> graders) {
        public Case {
            Objects.requireNonNull(name, "name");
            history = history == null ? List.of() : List.copyOf(history);
            Objects.requireNonNull(input, "input");
            metadata = JsonCodec.immutableMap(metadata);
            graders = graders == null ? List.of() : List.copyOf(graders);
        }

        public String inputText() {
            return input.text();
        }

        public static Case of(String name, String input, Grader... graders) {
            return new Case(
                    name,
                    List.of(),
                    Message.user(Objects.requireNonNull(input, "input")),
                    null,
                    Map.of(),
                    graderList(graders));
        }

        public static Case of(String name, String input, String expected, Grader... graders) {
            return new Case(
                    name,
                    List.of(),
                    Message.user(Objects.requireNonNull(input, "input")),
                    expected,
                    Map.of(),
                    graderList(graders));
        }

        public static Case of(String name, List<Message> history, String input, Grader... graders) {
            return new Case(
                    name,
                    history,
                    Message.user(Objects.requireNonNull(input, "input")),
                    null,
                    Map.of(),
                    graderList(graders));
        }

        public static Case of(String name, List<Message> history, Message.User input, Grader... graders) {
            return new Case(name, history, input, null, Map.of(), graderList(graders));
        }

        public static Case of(
                String name, List<Message> history, Message.User input, String expected, Grader... graders) {
            return new Case(name, history, input, expected, Map.of(), graderList(graders));
        }

        public Case withHistory(List<Message> updatedHistory) {
            return new Case(name, updatedHistory, input, expected, metadata, graders);
        }

        public Case withMetadata(Map<String, Object> extra) {
            if (extra == null || extra.isEmpty()) return this;
            Map<String, Object> merged = new LinkedHashMap<>(metadata);
            merged.putAll(extra);
            return new Case(name, history, input, expected, merged, graders);
        }

        public Case withGraders(Grader... extra) {
            return new Case(name, history, input, expected, metadata, combineGraders(graders, graderList(extra)));
        }
    }

    /** Execution and grading outcome of one {@link Case}. */
    public record CaseResult(
            Case evalCase, AgentResponse response, List<Grader.Result> grades, Throwable error, Duration duration) {
        public CaseResult {
            Objects.requireNonNull(evalCase, "evalCase");
            grades = grades == null ? List.of() : List.copyOf(grades);
            duration = duration == null ? Duration.ZERO : duration;
        }

        public boolean passed() {
            return error == null && grades.stream().allMatch(Grader.Result::passed);
        }

        public double averageScore() {
            if (error != null) return 0.0;
            if (grades.isEmpty()) return 1.0;
            double sum = 0.0;
            for (Grader.Result g : grades) sum += g.score();
            return sum / grades.size();
        }
    }

    /** Aggregated immutable report across an entire {@link Eval} suite run. */
    public record Report(String suiteName, List<CaseResult> results, Duration totalDuration) {
        public Report {
            suiteName = (suiteName == null || suiteName.isBlank()) ? "eval" : suiteName;
            results = results == null ? List.of() : List.copyOf(results);
            totalDuration = totalDuration == null ? Duration.ZERO : totalDuration;
        }

        public int total() {
            return results.size();
        }

        public int passedCount() {
            return (int) results.stream().filter(CaseResult::passed).count();
        }

        public int failedCount() {
            return total() - passedCount();
        }

        public double passRate() {
            return results.isEmpty() ? 0.0 : (double) passedCount() / results.size();
        }

        public double averageScore() {
            if (results.isEmpty()) return 0.0;
            double sum = 0.0;
            for (CaseResult r : results) sum += r.averageScore();
            return sum / results.size();
        }

        public Usage totalUsage() {
            Usage sum = Usage.ZERO;
            for (CaseResult r : results) {
                if (r.response() != null) sum = sum.plus(r.response().usage());
            }
            return sum;
        }

        /** Asserts that {@link #passRate()} is at least {@code minPassRate} (in {@code [0.0, 1.0]}). */
        public Report assertPassRate(double minPassRate) {
            if (Double.isNaN(minPassRate) || minPassRate < 0.0 || minPassRate > 1.0) {
                throw new IllegalArgumentException("minPassRate must be in [0.0, 1.0], got: " + minPassRate);
            }
            if (passRate() + 1e-9 < minPassRate) {
                throw new AssertionError(String.format(
                        Locale.ROOT,
                        "Eval suite '%s' pass rate %.1f%% is below required %.1f%%%n%s",
                        suiteName,
                        passRate() * 100.0,
                        minPassRate * 100.0,
                        summary()));
            }
            return this;
        }

        public Report assertAllPassed() {
            return assertPassRate(1.0);
        }

        /** Renders a machine-readable JSON representation of this report for CI artifacts. */
        public String toJson() {
            List<Map<String, Object>> caseRows = new ArrayList<>(results.size());
            for (CaseResult r : results) {
                List<Map<String, Object>> gradeRows = r.grades().stream()
                        .map(g -> JsonCodec.obj(
                                "name", g.name(), "passed", g.passed(), "score", g.score(), "reason", g.reason()))
                        .toList();
                caseRows.add(JsonCodec.obj(
                        "name",
                        r.evalCase().name(),
                        "passed",
                        r.passed(),
                        "averageScore",
                        r.averageScore(),
                        "durationMs",
                        r.duration().toMillis(),
                        "turns",
                        r.response() != null ? r.response().turns() : 0,
                        "tokens",
                        r.response() != null ? r.response().usage().totalTokens() : 0L,
                        "error",
                        r.error() != null ? r.error().toString() : null,
                        "grades",
                        gradeRows));
            }
            return JsonCodec.write(JsonCodec.obj(
                    "suiteName", suiteName,
                    "total", total(),
                    "passed", passedCount(),
                    "failed", failedCount(),
                    "passRate", passRate(),
                    "averageScore", averageScore(),
                    "totalDurationMs", totalDuration.toMillis(),
                    "totalUsage", JsonCodec.encodeUsage(totalUsage()),
                    "results", caseRows));
        }

        /** Renders a compact, CI-log-friendly summary table of every case and failure reason. */
        public String summary() {
            Usage usage = totalUsage();
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(
                    Locale.ROOT,
                    "Eval '%s': %d/%d passed (%.1f%%), avgScore=%.2f, tokens=%d, cacheHit=%.1f%%, elapsed=%dms%n",
                    suiteName,
                    passedCount(),
                    total(),
                    passRate() * 100.0,
                    averageScore(),
                    usage.totalTokens(),
                    usage.cacheHitRate() * 100.0,
                    totalDuration.toMillis()));
            for (CaseResult r : results) {
                String status = r.passed() ? "PASS" : "FAIL";
                long tokens = r.response() != null ? r.response().usage().totalTokens() : 0;
                int turns = r.response() != null ? r.response().turns() : 0;
                sb.append(String.format(
                        Locale.ROOT,
                        "  [%s] %-24s score=%.2f turns=%d tokens=%d time=%dms%n",
                        status,
                        r.evalCase().name(),
                        r.averageScore(),
                        turns,
                        tokens,
                        r.duration().toMillis()));
                if (r.error() != null) {
                    sb.append("         error: ")
                            .append(r.error().getClass().getSimpleName())
                            .append(": ")
                            .append(r.error().getMessage())
                            .append('\n');
                }
                for (Grader.Result g : r.grades()) {
                    if (!g.passed()) {
                        sb.append("         - ")
                                .append(g.name())
                                .append(" (")
                                .append(String.format(Locale.ROOT, "%.2f", g.score()))
                                .append("): ")
                                .append(g.reason())
                                .append('\n');
                    }
                }
            }
            return sb.toString();
        }
    }

    public static final class SuiteBuilder {
        private final String name;
        private Function<Case, AgentResponse> executor;
        private boolean singleSessionTarget;
        private final List<Grader> globalGraders = new ArrayList<>();
        private final List<Case> cases = new ArrayList<>();
        private int concurrency = 1;
        private CancellationToken cancellation = CancellationToken.none();

        private SuiteBuilder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public SuiteBuilder target(AgentRunner runner) {
            Objects.requireNonNull(runner, "runner");
            this.singleSessionTarget = runner instanceof AgentSession;
            this.executor = c -> {
                if (c.history().isEmpty()) {
                    if (runner instanceof Agent agent) {
                        return agent.stream(List.of(c.input()))
                                .cancellation(cancellation)
                                .complete();
                    }
                    if (runner instanceof AgentSession session) {
                        return session.stream(List.of(c.input()))
                                .cancellation(cancellation)
                                .complete();
                    }
                    return runner.run(List.of(c.input()));
                }
                if (runner instanceof Agent agent) {
                    try (AgentSession session = agent.newSession("eval-" + UUID.randomUUID(), c.history())) {
                        return session.stream(List.of(c.input()))
                                .cancellation(cancellation)
                                .complete();
                    }
                }
                List<Message> messages = new ArrayList<>(c.history().size() + 1);
                messages.addAll(c.history());
                messages.add(c.input());
                if (runner instanceof AgentSession session) {
                    return session.stream(messages).cancellation(cancellation).complete();
                }
                return runner.run(messages);
            };
            return this;
        }

        /** Custom per-case task allowing fresh sessions, workspaces, or model options. */
        public SuiteBuilder task(Function<Case, AgentResponse> task) {
            this.singleSessionTarget = false;
            this.executor = Objects.requireNonNull(task, "task");
            return this;
        }

        public SuiteBuilder grader(Grader... graders) {
            globalGraders.addAll(graderList(graders));
            return this;
        }

        public SuiteBuilder graders(Collection<? extends Grader> graders) {
            if (graders != null) {
                for (Grader g : graders) if (g != null) globalGraders.add(g);
            }
            return this;
        }

        public SuiteBuilder addCase(Case evalCase) {
            cases.add(Objects.requireNonNull(evalCase, "evalCase"));
            return this;
        }

        public SuiteBuilder addCase(String name, String input, Grader... caseGraders) {
            return addCase(Case.of(name, input, caseGraders));
        }

        public SuiteBuilder addCase(String name, String input, String expected, Grader... caseGraders) {
            return addCase(Case.of(name, input, expected, caseGraders));
        }

        public SuiteBuilder addCases(Collection<Case> evalCases) {
            if (evalCases != null) evalCases.forEach(this::addCase);
            return this;
        }

        public SuiteBuilder concurrency(int maxParallel) {
            if (maxParallel < 1) throw new IllegalArgumentException("concurrency must be >= 1");
            this.concurrency = maxParallel;
            return this;
        }

        public SuiteBuilder cancellation(CancellationToken cancellation) {
            this.cancellation = cancellation == null ? CancellationToken.none() : cancellation;
            return this;
        }

        public Report run() {
            if (executor == null) throw new IllegalStateException("Eval target is required");
            if (singleSessionTarget && concurrency > 1) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "AgentSession target cannot be run with concurrency > 1 (use Agent or a per-case task)");
            }
            Instant suiteStart = Instant.now();
            List<Case> snapshot = List.copyOf(cases);
            List<Grader> sharedGraders = List.copyOf(globalGraders);

            List<CaseResult> results;
            if (concurrency == 1 || snapshot.size() <= 1) {
                results = new ArrayList<>(snapshot.size());
                for (Case c : snapshot) {
                    cancellation.throwIfCancelled();
                    CaseResult cr = runOne(c, sharedGraders);
                    if (cancellation.isCancelled()) cancellation.throwIfCancelled();
                    results.add(cr);
                }
            } else {
                Semaphore permits = new Semaphore(concurrency);
                List<Future<CaseResult>> futures = new ArrayList<>(snapshot.size());
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (Case c : snapshot) {
                        futures.add(pool.submit(() -> {
                            cancellation.throwIfCancelled();
                            cancellation.runInterruptibly(() -> {
                                permits.acquire();
                                return null;
                            });
                            try {
                                cancellation.throwIfCancelled();
                                return runOne(c, sharedGraders);
                            } finally {
                                permits.release();
                            }
                        }));
                    }
                    results = new ArrayList<>(snapshot.size());
                    for (int i = 0; i < futures.size(); i++) {
                        try {
                            results.add(futures.get(i).get());
                        } catch (InterruptedException e) {
                            pool.shutdownNow();
                            Thread.currentThread().interrupt();
                            cancellation.throwIfCancelled();
                            results.add(new CaseResult(snapshot.get(i), null, List.of(), e, Duration.ZERO));
                        } catch (java.util.concurrent.ExecutionException e) {
                            Throwable cause = e.getCause() != null ? e.getCause() : e;
                            if (cause instanceof JiException je && je.code() == JiException.Code.ABORTED) {
                                pool.shutdownNow();
                                throw je;
                            }
                            results.add(new CaseResult(snapshot.get(i), null, List.of(), cause, Duration.ZERO));
                        }
                    }
                    if (cancellation.isCancelled()) {
                        pool.shutdownNow();
                        cancellation.throwIfCancelled();
                    }
                }
            }
            return new Report(name, results, Duration.between(suiteStart, Instant.now()));
        }

        private CaseResult runOne(Case c, List<Grader> sharedGraders) {
            Instant started = Instant.now();
            try {
                AgentResponse response = Objects.requireNonNull(
                        executor.apply(c), "Eval target returned null AgentResponse for case: " + c.name());
                List<Grader> allGraders = combineGraders(sharedGraders, c.graders());
                List<Grader.Result> grades = new ArrayList<>(allGraders.size());
                for (Grader g : allGraders) {
                    try {
                        grades.add(Objects.requireNonNull(g.grade(c, response), "Grader returned null Result"));
                    } catch (Throwable graderError) {
                        grades.add(Grader.Result.fail(
                                "graderError",
                                graderError.getClass().getSimpleName() + ": " + graderError.getMessage()));
                    }
                }
                return new CaseResult(c, response, grades, null, Duration.between(started, Instant.now()));
            } catch (Throwable error) {
                return new CaseResult(c, null, List.of(), error, Duration.between(started, Instant.now()));
            }
        }
    }

    private static List<Grader> combineGraders(List<Grader> global, List<Grader> perCase) {
        List<Grader> all = new ArrayList<>(global.size() + perCase.size());
        all.addAll(global);
        all.addAll(perCase);
        return all;
    }

    private static List<Grader> graderList(Grader... graders) {
        return graders == null || graders.length == 0
                ? List.of()
                : Arrays.stream(graders).filter(Objects::nonNull).toList();
    }
}
