package io.github.bubbletea007.ji.eval;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentRunner;

/**
 * Lightweight, JUnit-agnostic agent evaluation suite runner executing datasets concurrently on
 * Java 21 virtual threads and producing structured {@link Report}s suitable for CI deployment gates.
 */
public final class Eval {
    private Eval() {}

    public static SuiteBuilder suite(String name) {
        return new SuiteBuilder(name);
    }

    /** Single immutable evaluation test case. */
    public record Case(String name, String input, String expected, Map<String, Object> metadata, List<Grader> graders) {
        public Case {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(input, "input");
            metadata = JsonCodec.immutableMap(metadata);
            graders = graders == null ? List.of() : List.copyOf(graders);
        }

        public static Case of(String name, String input, Grader... graders) {
            return new Case(name, input, null, Map.of(), graderList(graders));
        }

        public static Case of(String name, String input, String expected, Grader... graders) {
            return new Case(name, input, expected, Map.of(), graderList(graders));
        }

        public Case withMetadata(Map<String, Object> extra) {
            return new Case(name, input, expected, extra, graders);
        }

        public Case withGraders(Grader... extra) {
            return new Case(name, input, expected, metadata, combineGraders(graders, graderList(extra)));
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
        private final List<Grader> globalGraders = new ArrayList<>();
        private final List<Case> cases = new ArrayList<>();
        private int concurrency = 1;

        private SuiteBuilder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public SuiteBuilder target(AgentRunner runner) {
            Objects.requireNonNull(runner, "runner");
            this.executor = c -> runner.run(c.input());
            return this;
        }

        /** Custom per-case task allowing fresh sessions, workspaces, or model options. */
        public SuiteBuilder task(Function<Case, AgentResponse> task) {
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

        public Report run() {
            if (executor == null) throw new IllegalStateException("Eval target is required");
            Instant suiteStart = Instant.now();
            List<Case> snapshot = List.copyOf(cases);
            List<Grader> sharedGraders = List.copyOf(globalGraders);

            List<CaseResult> results;
            if (concurrency == 1 || snapshot.size() <= 1) {
                results = new ArrayList<>(snapshot.size());
                for (Case c : snapshot) results.add(runOne(c, sharedGraders));
            } else {
                Semaphore permits = new Semaphore(concurrency);
                List<CompletableFuture<CaseResult>> futures = new ArrayList<>(snapshot.size());
                for (Case c : snapshot) {
                    CompletableFuture<CaseResult> f = new CompletableFuture<>();
                    Thread.ofVirtual().name("ji-eval-" + c.name()).start(() -> {
                        try {
                            permits.acquire();
                            try {
                                f.complete(runOne(c, sharedGraders));
                            } finally {
                                permits.release();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            f.complete(new CaseResult(c, null, List.of(), e, Duration.ZERO));
                        } catch (Throwable t) {
                            f.complete(new CaseResult(c, null, List.of(), t, Duration.ZERO));
                        }
                    });
                    futures.add(f);
                }
                results = futures.stream().map(CompletableFuture::join).toList();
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
