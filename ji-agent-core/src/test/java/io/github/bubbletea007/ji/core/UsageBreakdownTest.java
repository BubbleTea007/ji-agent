package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.middleware.Subagents;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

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
    void contextReporterAcceptsBackgroundUsageAndIgnoresReportsAfterSettlement() throws Exception {
        AtomicReference<UsageReporter> captured = new AtomicReference<>();
        Usage sideUsage = new Usage(2, 3, 0, 0, 0, 5);
        AgentTool<Map<String, Object>> side = AgentTool.ofMap("side", "Side", Schema.emptyObject(), (args, ctx) -> {
            captured.set(ctx.usageReporter());
            Thread reporter =
                    new Thread(() -> ctx.usageReporter().record("tool:side", "test", "side-model", sideUsage));
            reporter.start();
            reporter.join(5_000);
            return ToolResult.text("side-done");
        });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "main"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("t1", "side", Map.of())),
                        "test",
                        "main",
                        new Usage(1, 1, 0, 0, 0, 2),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "main", 2, 1, "final"));

        AgentResponse response = Agent.builder(model).tool(side).build().run("go");

        assertThat(response.usage().totalTokens()).isEqualTo(2 + 5 + 3);
        assertThat(response.usageBreakdown())
                .containsEntry(new UsageKey("model", "test", "main"), new Usage(3, 2, 0, 0, 0, 5))
                .containsEntry(new UsageKey("tool:side", "test", "side-model"), sideUsage);
        // Late report after the run settled is ignored without affecting the frozen response.
        captured.get().record("tool:side", "test", "side-model", new Usage(100, 100, 0, 0, 0, 200));
    }

    @Test
    void externallyReportedUsagePersistsAsUsageRecordAndLateReportsAreDropped() {
        AtomicReference<UsageReporter> captured = new AtomicReference<>();
        Usage sideUsage = new Usage(2, 3, 0, 0, 0, 5);
        AgentTool<Map<String, Object>> side = AgentTool.ofMap("side", "Side", Schema.emptyObject(), (args, ctx) -> {
            captured.set(ctx.usageReporter());
            Thread reporter =
                    new Thread(() -> ctx.usageReporter().record("tool:side", "test", "side-model", sideUsage));
            reporter.start();
            try {
                reporter.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.text("side-done");
        });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "main"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("t1", "side", Map.of())),
                        "test",
                        "main",
                        new Usage(1, 1, 0, 0, 0, 2),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "main", 2, 1, "final"));
        Agent agent = Agent.builder(model).tool(side).build();
        SessionStore store = SessionStore.inMemory();
        try (SessionManager manager = SessionManager.builder(agent, store).build();
                AgentSession session = manager.open("reported-usage")) {
            session.run("go");
            captured.get().record("tool:side", "test", "side-model", new Usage(100, 100, 0, 0, 0, 200));
        }

        List<SessionEntry> entries = store.load("reported-usage");
        assertThat(entries)
                .filteredOn(SessionEntry.UsageRecord.class::isInstance)
                .hasSize(1)
                .anyMatch(e -> e instanceof SessionEntry.UsageRecord u
                        && "tool:side".equals(u.source())
                        && sideUsage.equals(u.usage()));
    }

    @Test
    void nestedAsToolSubagentsAndToolSourcesComposeWithoutDoublePrefix() {
        Usage meterUsage = new Usage(3, 2, 0, 0, 0, 5);
        AgentTool<Map<String, Object>> meter = AgentTool.ofMap(
                "meter",
                "Meter",
                Schema.emptyObject(),
                (args, ctx) -> ToolResult.text("metered").withUsage(meterUsage));
        FauxChatModel workerModel = new FauxChatModel(ModelInfo.of("test", "worker-model"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("w1", "meter", Map.of())),
                        "test",
                        "worker-model",
                        new Usage(4, 6, 0, 0, 0, 10),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "worker-model", 1, 0, "worker-done"));
        Agent worker = Agent.builder(workerModel).tool(meter).build();
        Subagents subagents =
                Subagents.builder().agent("worker", "Worker", worker).build();
        FauxChatModel midModel = new FauxChatModel(ModelInfo.of("test", "mid-model"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall(
                                "m1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "worker", "task", "measure"))),
                        "test",
                        "mid-model",
                        new Usage(2, 3, 0, 0, 0, 5),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("m2", Subagents.AWAIT_TOOL_NAME, Map.of())),
                        "test",
                        "mid-model",
                        new Usage(3, 3, 0, 0, 0, 6),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "mid-model", 4, 3, "delegated"));
        Agent middle = Agent.builder(midModel).plugin(subagents).build();
        FauxChatModel topModel = new FauxChatModel(ModelInfo.of("test", "main-model"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("t1", "delegate", Map.of("task", "run"))),
                        "test",
                        "main-model",
                        new Usage(1, 1, 0, 0, 0, 2),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(assistant("test", "main-model", 2, 1, "top-done"));
        Agent top = Agent.builder(topModel)
                .tool(middle.asTool("delegate", "Delegate"))
                .build();

        AgentResponse response = top.run("go");

        assertThat(response.text()).isEqualTo("top-done");
        assertThat(response.usageBreakdown())
                .containsEntry(new UsageKey("model", "test", "main-model"), new Usage(3, 2, 0, 0, 0, 5))
                .containsEntry(new UsageKey("tool:delegate", "test", "mid-model"), new Usage(9, 9, 0, 0, 0, 18))
                .containsEntry(
                        new UsageKey("tool:delegate/tool:spawn_agent/worker", "test", "worker-model"),
                        new Usage(5, 6, 0, 0, 0, 11))
                .containsEntry(new UsageKey("tool:delegate/tool:spawn_agent/worker/tool:meter", "", ""), meterUsage);
        assertThat(response.usage().totalTokens()).isEqualTo(5 + 18 + 11 + 5);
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
