package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** P2: lossless usage grouping by {@code (source, provider, modelId)} and mid-flight budget trips. */
class UsageBreakdownTest {

    @Test
    void handoffSplitsUsageByModel() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage")).enqueue(handoffCall(10, 5));
        FauxChatModel specialistModel = new FauxChatModel(ModelInfo.of("test", "specialist"))
                .enqueue(assistant("test", "specialist", 7, 3, "handled"));
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage")
                .tool(Handoff.to("transfer", "Transfer", specialist))
                .build();

        try (AgentSession session = triage.newSession("usage-handoff")) {
            AgentResponse response = session.run("go");
            assertThat(response.text()).isEqualTo("handled");
            assertThat(response.usage().totalTokens()).isEqualTo(25);
            assertThat(response.usageBreakdown())
                    .containsEntry(new UsageKey("model", "test", "triage"), new Usage(10, 5, 0, 0, 0, 15))
                    .containsEntry(new UsageKey("model", "test", "specialist"), new Usage(7, 3, 0, 0, 0, 10));
        }
    }

    @Test
    void asToolUsageIsReportedOnceWithToolPrefix() {
        FauxChatModel workerModel =
                new FauxChatModel(ModelInfo.of("test", "worker")).enqueue(assistant("test", "worker", 4, 2, "done"));
        Agent worker = Agent.of(workerModel, "Worker");
        FauxChatModel mainModel = new FauxChatModel(ModelInfo.of("test", "main"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("t1", "delegate", Map.of("task", "x"))),
                        "test",
                        "main",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "main", 3, 1, "final"));
        Agent main = Agent.builder(mainModel)
                .tool(worker.asTool("delegate", "Delegate"))
                .build();

        AgentResponse response = main.run("go");

        assertThat(response.text()).isEqualTo("final");
        assertThat(response.usage().totalTokens())
                .as("breakdown=%s", response.usageBreakdown())
                .isEqualTo(10);
        assertThat(response.usageBreakdown())
                .containsEntry(new UsageKey("model", "test", "main"), new Usage(3, 1, 0, 0, 0, 4))
                .containsEntry(new UsageKey("tool:delegate", "test", "worker"), new Usage(4, 2, 0, 0, 0, 6))
                .hasSize(2);
    }

    @Test
    void subagentUsageTripsParentBudgetMidFlight() {
        FauxChatModel workerModel =
                new FauxChatModel(ModelInfo.of("test", "worker")).enqueue(assistant("test", "worker", 100, 0, "big"));
        Agent worker = Agent.builder(workerModel).maxTotalTokens(1_000).build();
        FauxChatModel mainModel =
                new FauxChatModel(ModelInfo.of("test", "main")).enqueueToolCall("t1", "delegate", Map.of("task", "x"));
        Agent main = Agent.builder(mainModel)
                .tool(worker.asTool("delegate", "Delegate"))
                .maxTotalTokens(50)
                .build();

        assertThatThrownBy(() -> main.run("go"))
                .isInstanceOfSatisfying(
                        JiException.class,
                        error -> assertThat(error.is(JiException.Code.BUDGET_EXCEEDED))
                                .isTrue());
    }

    @Test
    void sevenArgumentConstructorRemainsSourceCompatible() {
        AgentResponse response = new AgentResponse(
                null, List.of(), List.of(), Usage.ZERO, 0, Duration.ZERO, AgentResponse.Metrics.EMPTY);

        assertThat(response.logicalRunId()).isNull();
        assertThat(response.usageBreakdown()).isEmpty();
        assertThat(response.isSuspended()).isFalse();
    }

    private static Message.Assistant handoffCall(long input, long output) {
        return new Message.Assistant(
                List.of(Content.toolCall("h1", "transfer", Map.of("reason", "specialist"))),
                "test",
                "triage",
                new Usage(input, output, 0, 0, 0, input + output),
                StopReason.TOOL_USE,
                null);
    }

    private static Message.Assistant assistant(String provider, String model, long input, long output, String text) {
        return new Message.Assistant(
                List.of(Content.text(text)),
                provider,
                model,
                new Usage(input, output, 0, 0, 0, input + output),
                StopReason.STOP,
                null);
    }
}
