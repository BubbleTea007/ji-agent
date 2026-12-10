package io.github.bubbletea007.ji.eval;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Context;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.core.AgentResponse;

/**
 * Composable evaluation grader (aligned with OpenAI Evals {@code Grader} semantics) supporting
 * deterministic output checks, tool-trajectory assertions, budget guardrails, and structured
 * LLM-as-a-Judge scoring.
 */
@FunctionalInterface
public interface Grader {

    /** Normalized evaluation verdict for one grader on one {@link Eval.Case}. */
    record Result(String name, boolean passed, double score, String reason) {
        public Result {
            name = (name == null || name.isBlank()) ? "grader" : name;
            score = Double.isNaN(score) ? 0.0 : Math.max(0.0, Math.min(1.0, score));
            reason = reason == null ? "" : reason;
        }

        public static Result pass(String name, String reason) {
            return new Result(name, true, 1.0, reason);
        }

        public static Result fail(String name, String reason) {
            return new Result(name, false, 0.0, reason);
        }

        public static Result scored(String name, double score, double passThreshold, String reason) {
            double clamped = Double.isNaN(score) ? 0.0 : Math.max(0.0, Math.min(1.0, score));
            return new Result(name, clamped >= passThreshold, clamped, reason);
        }
    }

    /** Structured verdict schema used by {@link #llmJudge(ChatModel, String, double)}. */
    @Description("Structured evaluation verdict for an agent response.")
    record JudgeVerdict(
            @Description("Normalized quality score between 0.0 (completely wrong) and 1.0 (completely correct).")
            double score,

            @Description("Concise justification for the assigned score.")
            String reason) {}

    Result grade(Eval.Case evalCase, AgentResponse response);

    /** Returns a copy of this grader reporting results under {@code customName}. */
    default Grader named(String customName) {
        Objects.requireNonNull(customName, "customName");
        return (evalCase, response) -> {
            Result r = grade(evalCase, response);
            return new Result(customName, r.passed(), r.score(), r.reason());
        };
    }

    // -------------------------------------------------------------------------
    // Output graders
    // -------------------------------------------------------------------------

    static Grader contains(String substring) {
        Objects.requireNonNull(substring, "substring");
        return (c, res) -> res.text().contains(substring)
                ? Result.pass("contains", "Output contains \"" + substring + "\"")
                : Result.fail("contains", "Expected output to contain \"" + substring + "\"");
    }

    static Grader containsIgnoreCase(String substring) {
        Objects.requireNonNull(substring, "substring");
        String needle = substring.toLowerCase(Locale.ROOT);
        return (c, res) -> res.text().toLowerCase(Locale.ROOT).contains(needle)
                ? Result.pass("containsIgnoreCase", "Output contains \"" + substring + "\"")
                : Result.fail("containsIgnoreCase", "Expected output to contain (ignore case) \"" + substring + "\"");
    }

    static Grader notContains(String forbidden) {
        Objects.requireNonNull(forbidden, "forbidden");
        return (c, res) -> !res.text().contains(forbidden)
                ? Result.pass("notContains", "Output omits \"" + forbidden + "\"")
                : Result.fail("notContains", "Output unexpectedly contained \"" + forbidden + "\"");
    }

    static Grader matches(String regex) {
        Pattern pattern = Pattern.compile(Objects.requireNonNull(regex, "regex"), Pattern.DOTALL);
        return (c, res) -> pattern.matcher(res.text()).find()
                ? Result.pass("matches", "Output matched /" + regex + "/")
                : Result.fail("matches", "Output did not match /" + regex + "/");
    }

    static Grader exactMatch(String expected) {
        Objects.requireNonNull(expected, "expected");
        return (c, res) -> expected.equals(res.text().trim())
                ? Result.pass("exactMatch", "Exact match")
                : Result.fail(
                        "exactMatch",
                        "Expected \"" + expected + "\" but got \"" + res.text().trim() + "\"");
    }

    // -------------------------------------------------------------------------
    // Tool trajectory graders
    // -------------------------------------------------------------------------

    static Grader calledTool(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return (c, res) -> {
            List<String> names = toolCallNames(res);
            return names.contains(toolName)
                    ? Result.pass("calledTool", "Called " + toolName)
                    : Result.fail("calledTool", "Tool \"" + toolName + "\" was not called; actual=" + names);
        };
    }

    static Grader notCalledTool(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        return (c, res) -> {
            List<String> names = toolCallNames(res);
            return !names.contains(toolName)
                    ? Result.pass("notCalledTool", "Did not call " + toolName)
                    : Result.fail("notCalledTool", "Forbidden tool \"" + toolName + "\" was called; actual=" + names);
        };
    }

    /** Verifies that {@code expectedOrder} appears as an ordered subsequence in the run's tool calls. */
    static Grader calledToolsInOrder(String... expectedOrder) {
        Objects.requireNonNull(expectedOrder, "expectedOrder");
        List<String> expected = List.of(expectedOrder);
        return (c, res) -> {
            List<String> actual = toolCallNames(res);
            int matched = 0;
            for (String call : actual) {
                if (matched < expected.size() && expected.get(matched).equals(call)) matched++;
            }
            return matched == expected.size()
                    ? Result.pass("calledToolsInOrder", "Matched sequence " + expected)
                    : Result.fail("calledToolsInOrder", "Expected subsequence " + expected + " but observed " + actual);
        };
    }

    static Grader toolArgumentsMatch(String toolName, Predicate<Map<String, Object>> predicate) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(predicate, "predicate");
        return (c, res) -> {
            List<Content.ToolCall> matching = toolCalls(res).stream()
                    .filter(tc -> toolName.equals(tc.name()))
                    .toList();
            if (matching.isEmpty()) {
                return Result.fail("toolArgumentsMatch", "Tool \"" + toolName + "\" was never called");
            }
            boolean ok = matching.stream().anyMatch(tc -> predicate.test(tc.arguments()));
            return ok
                    ? Result.pass("toolArgumentsMatch", "Arguments matched for " + toolName)
                    : Result.fail("toolArgumentsMatch", "No call to \"" + toolName + "\" satisfied argument predicate");
        };
    }

    static Grader noToolErrors() {
        return (c, res) -> {
            List<String> failed = res.newMessages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .filter(Message.ToolResult::isError)
                    .map(tr -> tr.toolName() + ": " + tr.text())
                    .toList();
            return failed.isEmpty()
                    ? Result.pass("noToolErrors", "Zero tool errors")
                    : Result.fail("noToolErrors", "Tool error(s): " + String.join("; ", failed));
        };
    }

    // -------------------------------------------------------------------------
    // Budget & latency graders
    // -------------------------------------------------------------------------

    static Grader withinTurns(int maxTurns) {
        if (maxTurns <= 0) throw new IllegalArgumentException("maxTurns must be > 0");
        return (c, res) -> res.turns() <= maxTurns
                ? Result.pass("withinTurns", res.turns() + " <= " + maxTurns + " turns")
                : Result.fail("withinTurns", "Used " + res.turns() + " turns (limit " + maxTurns + ")");
    }

    static Grader withinTokens(long maxTotalTokens) {
        if (maxTotalTokens <= 0) throw new IllegalArgumentException("maxTotalTokens must be > 0");
        return (c, res) -> {
            long used = res.usage().totalTokens();
            return used <= maxTotalTokens
                    ? Result.pass("withinTokens", used + " <= " + maxTotalTokens + " tokens")
                    : Result.fail("withinTokens", "Used " + used + " tokens (limit " + maxTotalTokens + ")");
        };
    }

    static Grader withinDuration(Duration maxDuration) {
        Objects.requireNonNull(maxDuration, "maxDuration");
        return (c, res) -> res.duration().compareTo(maxDuration) <= 0
                ? Result.pass("withinDuration", res.duration().toMillis() + "ms <= " + maxDuration.toMillis() + "ms")
                : Result.fail(
                        "withinDuration",
                        "Took " + res.duration().toMillis() + "ms (limit " + maxDuration.toMillis() + "ms)");
    }

    // -------------------------------------------------------------------------
    // Custom & LLM-as-a-Judge graders
    // -------------------------------------------------------------------------

    static Grader check(String name, Predicate<AgentResponse> predicate) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(predicate, "predicate");
        return (c, res) -> predicate.test(res) ? Result.pass(name, "Check passed") : Result.fail(name, "Check failed");
    }

    static Grader llmJudge(ChatModel judgeModel, String rubric) {
        return llmJudge(judgeModel, rubric, 0.7);
    }

    /**
     * Evaluates an agent's final output against {@code rubric} using structured JSON Schema output
     * ({@link JudgeVerdict}) on {@code judgeModel}.
     */
    static Grader llmJudge(ChatModel judgeModel, String rubric, double passThreshold) {
        Objects.requireNonNull(judgeModel, "judgeModel");
        Objects.requireNonNull(rubric, "rubric");
        double threshold = Math.max(0.0, Math.min(1.0, passThreshold));
        return (c, res) -> {
            StringBuilder prompt = new StringBuilder();
            prompt.append("Rubric:\n").append(rubric).append("\n\n");
            prompt.append("User Input:\n").append(c.input()).append("\n\n");
            if (c.expected() != null && !c.expected().isBlank()) {
                prompt.append("Reference Expected Answer:\n")
                        .append(c.expected())
                        .append("\n\n");
            }
            List<String> tools = toolCallNames(res);
            if (!tools.isEmpty()) {
                prompt.append("Tools Called:\n")
                        .append(String.join(", ", tools))
                        .append("\n\n");
            }
            prompt.append("Agent Output:\n").append(res.text());

            JudgeVerdict verdict = judgeModel.complete(
                    Context.of(
                            "You are a strict, impartial AI evaluation judge. Score the agent output from 0.0 to 1.0 against the rubric.",
                            List.of(Message.user(prompt.toString())),
                            List.of()),
                    JudgeVerdict.class);
            return Result.scored("llmJudge", verdict.score(), threshold, verdict.reason());
        };
    }

    static List<Content.ToolCall> toolCalls(AgentResponse response) {
        if (response == null) return List.of();
        List<Content.ToolCall> calls = new ArrayList<>();
        for (Message m : response.newMessages()) {
            if (m instanceof Message.Assistant a) calls.addAll(a.toolCalls());
        }
        return calls;
    }

    static List<String> toolCallNames(AgentResponse response) {
        return toolCalls(response).stream().map(Content.ToolCall::name).toList();
    }

    static List<Grader> combine(List<Grader> global, List<Grader> perCase) {
        List<Grader> all = new ArrayList<>(global.size() + perCase.size());
        all.addAll(global);
        all.addAll(perCase);
        return all;
    }

    static List<Grader> listOf(Grader... graders) {
        return graders == null || graders.length == 0
                ? List.of()
                : Arrays.stream(graders).filter(Objects::nonNull).toList();
    }
}
