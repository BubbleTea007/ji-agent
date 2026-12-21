package io.github.bubbletea007.ji.middleware;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.core.UsageKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubagentsTest {

    @Test
    void spawnsParallelBackgroundSubagentsAwaitsAllRollsUpUsageOnceAndSupportsSessionContinuation() {
        CountDownLatch bothRunning = new CountDownLatch(2);
        List<Integer> researcherHistorySizes = new CopyOnWriteArrayList<>();

        ChatModel researcherModel = new ChatModel() {
            final ModelInfo info = new ModelInfo("stub", "researcher-m", 128_000, false);

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                int msgCount = request.prompt().messages().size();
                researcherHistorySizes.add(msgCount);
                if (msgCount == 1) {
                    bothRunning.countDown();
                    awaitLatch(bothRunning);
                    return assistant("Finding A", new Usage(10, 5, 0, 0, 0, 15));
                }
                return assistant("Follow-up A2 (history=" + msgCount + ")", new Usage(20, 5, 0, 0, 0, 25));
            }
        };

        ChatModel reviewerModel = new ChatModel() {
            final ModelInfo info = new ModelInfo("stub", "reviewer-m", 128_000, false);

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                bothRunning.countDown();
                awaitLatch(bothRunning);
                return assistant("Review B", new Usage(12, 8, 0, 0, 0, 20));
            }
        };

        List<Subagents.TaskEvent> events = new CopyOnWriteArrayList<>();
        Subagents subagents = Subagents.builder()
                .agent("researcher", "Researches codebases", Agent.of(researcherModel))
                .agent("reviewer", "Reviews pull requests", Agent.of(reviewerModel))
                .onTaskEvent(events::add)
                .build();

        AtomicInteger turn = new AtomicInteger();
        Map<String, String> taskIdsByAgent = new HashMap<>();
        ChatModel coordinatorModel = new ChatModel() {
            final ModelInfo info = new ModelInfo("stub", "coord", 128_000, false);

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                collectSpawnedTaskIds(request.prompt().messages(), taskIdsByAgent);
                Usage u = new Usage(5, 5, 0, 0, 0, 10);
                return switch (turn.getAndIncrement()) {
                    case 0 ->
                        toolTurn(
                                u,
                                Content.toolCall(
                                        "c1",
                                        Subagents.SPAWN_TOOL_NAME,
                                        Map.of("agent", "researcher", "task", "Inspect auth")),
                                Content.toolCall(
                                        "c2",
                                        Subagents.SPAWN_TOOL_NAME,
                                        Map.of("agent", "reviewer", "task", "Check PR")));
                    case 1 ->
                        toolTurn(
                                u,
                                Content.toolCall(
                                        "c3",
                                        Subagents.AWAIT_TOOL_NAME,
                                        Map.of(
                                                "task_ids",
                                                List.of(
                                                        taskIdsByAgent.get("researcher"),
                                                        taskIdsByAgent.get("reviewer")))));
                    // Second await on same completed task MUST NOT double-count tokens
                    case 2 ->
                        toolTurn(
                                u,
                                Content.toolCall(
                                        "c4",
                                        Subagents.AWAIT_TOOL_NAME,
                                        Map.of("task_ids", List.of(taskIdsByAgent.get("researcher")))));
                    // Continue researcher's existing session!
                    case 3 ->
                        toolTurn(
                                u,
                                Content.toolCall(
                                        "c5",
                                        Subagents.SPAWN_TOOL_NAME,
                                        Map.of(
                                                "agent", "researcher",
                                                "task", "Check line 42",
                                                "task_id", taskIdsByAgent.get("researcher"))));
                    case 4 ->
                        toolTurn(
                                u,
                                Content.toolCall(
                                        "c6",
                                        Subagents.AWAIT_TOOL_NAME,
                                        Map.of("task_ids", List.of(taskIdsByAgent.get("researcher")))));
                    default -> assistant("Combined: Finding A + Review B + Follow-up A2", u);
                };
            }
        };

        AtomicReference<List<Subagents.TaskSnapshot>> runSnapshots = new AtomicReference<>();
        Agent coordinator = Agent.builder(coordinatorModel)
                .plugin(subagents)
                .interceptor(AgentInterceptor.afterRun((call, res) -> {
                    runSnapshots.set(Subagents.snapshots(call.context()));
                    return res;
                }))
                .build();

        assertThat(coordinator.tools())
                .extracting(AgentTool::name)
                .containsExactlyInAnyOrder(
                        Subagents.SPAWN_TOOL_NAME, Subagents.AWAIT_TOOL_NAME, Subagents.CANCEL_TOOL_NAME);

        AgentResponse response = coordinator.run("Delegate and synthesize.");
        assertThat(response.text()).contains("Follow-up A2");

        // Researcher turn 1 had 1 message; continuation turn 2 had 3 messages (user1, assistant1, user2)
        assertThat(researcherHistorySizes).containsExactly(1, 3);

        // Coordinator 6 turns (60) + researcher turn1 (15) + reviewer (20) + researcher turn2 (25) = 120
        assertThat(response.usage().totalTokens()).isEqualTo(120);
        assertThat(runSnapshots.get()).hasSize(2);
        assertThat(runSnapshots.get()).anySatisfy(s -> {
            assertThat(s.agentName()).isEqualTo("researcher");
            assertThat(s.output()).contains("Follow-up A2 (history=3)");
        });
        assertThat(events).anyMatch(e -> e.status() == Subagents.Status.COMPLETED);
    }

    @Test
    void supportsAnyModeRaceSelectiveCancelAndAutomaticOrphanShutdownOnParentExit() throws Exception {
        CountDownLatch slowStarted = new CountDownLatch(1);
        AtomicBoolean slowCancelled = new AtomicBoolean(false);
        CountDownLatch orphanStarted = new CountDownLatch(1);
        AtomicBoolean orphanCancelled = new AtomicBoolean(false);

        ChatModel fastModel = new ChatModel() {
            final ModelInfo info = new ModelInfo("stub", "fast", 128_000, false);

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                return assistant("fast-answer", Usage.ZERO);
            }
        };
        ChatModel slowModel = blockingModel(slowStarted, slowCancelled);
        ChatModel orphanModel = blockingModel(orphanStarted, orphanCancelled);

        Subagents subagents = Subagents.builder()
                .agent("fast", "Fast worker", Agent.of(fastModel))
                .agent("slow", "Slow worker", Agent.of(slowModel))
                .agent("orphan", "Background worker", Agent.of(orphanModel))
                .maxTotalSpawns(3)
                .build();

        AtomicInteger turn = new AtomicInteger();
        Map<String, String> taskIdsByAgent = new HashMap<>();
        ChatModel coordinatorModel = new ChatModel() {
            final ModelInfo info = new ModelInfo("stub", "coord", 128_000, false);

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                collectSpawnedTaskIds(request.prompt().messages(), taskIdsByAgent);
                return switch (turn.getAndIncrement()) {
                    case 0 ->
                        toolTurn(
                                Usage.ZERO,
                                Content.toolCall(
                                        "c1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "fast", "task", "quick")),
                                Content.toolCall(
                                        "c2", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "slow", "task", "forever")));
                    case 1 ->
                        toolTurn(
                                Usage.ZERO,
                                Content.toolCall(
                                        "c3",
                                        Subagents.AWAIT_TOOL_NAME,
                                        Map.of(
                                                "task_ids",
                                                List.of(taskIdsByAgent.get("fast"), taskIdsByAgent.get("slow")),
                                                "mode",
                                                "ANY")));
                    case 2 -> {
                        awaitLatch(slowStarted);
                        yield toolTurn(
                                Usage.ZERO,
                                Content.toolCall("c4", Subagents.AWAIT_TOOL_NAME, Map.of("timeout_seconds", 0)),
                                Content.toolCall(
                                        "c5",
                                        Subagents.CANCEL_TOOL_NAME,
                                        Map.of("task_id", taskIdsByAgent.get("slow"))));
                    }
                    case 3 ->
                        toolTurn(
                                Usage.ZERO,
                                Content.toolCall(
                                        "c6", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "orphan", "task", "bg")));
                    case 4 -> {
                        awaitLatch(orphanStarted);
                        yield toolTurn(
                                Usage.ZERO,
                                Content.toolCall(
                                        "c7",
                                        Subagents.SPAWN_TOOL_NAME,
                                        Map.of("agent", "fast", "task", "over-limit")));
                    }
                    default -> assistant("Finished early.", Usage.ZERO);
                };
            }
        };

        Agent coordinator = Agent.builder(coordinatorModel).plugin(subagents).build();
        AgentResponse res = coordinator.run("Race and clean up.");
        assertThat(res.text()).isEqualTo("Finished early.");

        // 4th spawn was cleanly rejected by maxTotalSpawns=3
        assertThat(res.newMessages().stream()
                        .filter(Message.ToolResult.class::isInstance)
                        .map(Message.ToolResult.class::cast)
                        .filter(Message.ToolResult::isError)
                        .map(Message.ToolResult::text))
                .anyMatch(t -> t.contains("spawn limit reached"));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while ((!slowCancelled.get() || !orphanCancelled.get()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(slowCancelled.get()).isTrue();
        assertThat(orphanCancelled.get()).isTrue();
    }

    @Test
    void unawaitedSubagentUsageIsReportedBeforeParentResponse() {
        CountDownLatch reported = new CountDownLatch(1);
        AgentTool<Map<String, Object>> signal =
                AgentTool.ofMap("signal", "Signal", Schema.emptyObject(), (args, ctx) -> {
                    reported.countDown();
                    return ToolResult.terminating("done");
                });
        FauxChatModel workerModel = new FauxChatModel(ModelInfo.of("test", "worker"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("w1", "signal", Map.of())),
                        "test",
                        "worker",
                        new Usage(12, 8, 0, 0, 0, 20),
                        StopReason.TOOL_USE,
                        null));
        Agent worker = Agent.builder(workerModel).tool(signal).build();
        Subagents subagents =
                Subagents.builder().agent("worker", "Worker", worker).build();
        ChatModel coordinator = new ChatModel() {
            final ModelInfo info = new ModelInfo("test", "coord", 128_000, false);
            final AtomicInteger turn = new AtomicInteger();

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                if (turn.getAndIncrement() == 0) {
                    return new Message.Assistant(
                            List.of(Content.toolCall(
                                    "c1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "worker", "task", "go"))),
                            "test",
                            "coord",
                            new Usage(2, 3, 0, 0, 0, 5),
                            StopReason.TOOL_USE,
                            null);
                }
                awaitLatch(reported);
                return new Message.Assistant(
                        List.of(Content.text("done")),
                        "test",
                        "coord",
                        new Usage(3, 4, 0, 0, 0, 7),
                        StopReason.STOP,
                        null);
            }
        };
        Agent agent = Agent.builder(coordinator).plugin(subagents).build();

        AgentResponse response = agent.run("start");

        assertThat(response.text()).isEqualTo("done");
        assertThat(response.usage().totalTokens()).isEqualTo(32);
        assertThat(response.usageBreakdown())
                .containsEntry(new UsageKey("model", "test", "coord"), new Usage(5, 7, 0, 0, 0, 12))
                .containsEntry(
                        new UsageKey("tool:spawn_agent/worker", "test", "worker"), new Usage(12, 8, 0, 0, 0, 20));
    }

    @Test
    void backgroundSubagentUsageRecordedBeforeCancellationIsKept() {
        CountDownLatch holdStarted = new CountDownLatch(1);
        AgentTool<Map<String, Object>> hold = AgentTool.ofMap("hold", "Hold", Schema.emptyObject(), (args, ctx) -> {
            holdStarted.countDown();
            ctx.cancellation().runInterruptibly(() -> {
                new CountDownLatch(1).await(15, TimeUnit.SECONDS);
                return null;
            });
            return ToolResult.text("released");
        });
        FauxChatModel workerModel = new FauxChatModel(ModelInfo.of("test", "worker"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("w1", "hold", Map.of())),
                        "test",
                        "worker",
                        new Usage(10, 5, 0, 0, 0, 15),
                        StopReason.TOOL_USE,
                        null));
        Agent worker = Agent.builder(workerModel).tool(hold).build();
        Subagents subagents =
                Subagents.builder().agent("worker", "Worker", worker).build();
        ChatModel coordinator = new ChatModel() {
            final ModelInfo info = new ModelInfo("test", "coord", 128_000, false);
            final AtomicInteger turn = new AtomicInteger();

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                if (turn.getAndIncrement() == 0) {
                    return new Message.Assistant(
                            List.of(Content.toolCall(
                                    "c1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "worker", "task", "go"))),
                            "test",
                            "coord",
                            Usage.ZERO,
                            StopReason.TOOL_USE,
                            null);
                }
                awaitLatch(holdStarted);
                return new Message.Assistant(
                        List.of(Content.text("done")),
                        "test",
                        "coord",
                        new Usage(2, 3, 0, 0, 0, 5),
                        StopReason.STOP,
                        null);
            }
        };
        AtomicReference<List<Subagents.TaskSnapshot>> snapshots = new AtomicReference<>();
        Agent agent = Agent.builder(coordinator)
                .plugin(subagents)
                .interceptor(AgentInterceptor.afterRun((call, res) -> {
                    snapshots.set(Subagents.snapshots(call.context()));
                    return res;
                }))
                .build();

        AgentResponse response = agent.run("start");

        assertThat(response.text()).isEqualTo("done");
        assertThat(response.usage().totalTokens()).isEqualTo(20);
        assertThat(response.usageBreakdown())
                .containsEntry(new UsageKey("model", "test", "coord"), new Usage(2, 3, 0, 0, 0, 5))
                .containsEntry(
                        new UsageKey("tool:spawn_agent/worker", "test", "worker"), new Usage(10, 5, 0, 0, 0, 15));
        assertThat(snapshots.get()).anySatisfy(s -> {
            assertThat(s.agentName()).isEqualTo("worker");
            assertThat(s.usage().totalTokens()).isEqualTo(15);
        });
    }

    @Test
    void backgroundSubagentTripsParentMaxTotalTokensWithoutAwait() {
        CountDownLatch reported = new CountDownLatch(1);
        AgentTool<Map<String, Object>> signal =
                AgentTool.ofMap("signal", "Signal", Schema.emptyObject(), (args, ctx) -> {
                    reported.countDown();
                    return ToolResult.terminating("done");
                });
        FauxChatModel workerModel = new FauxChatModel(ModelInfo.of("test", "worker"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("w1", "signal", Map.of())),
                        "test",
                        "worker",
                        new Usage(80, 40, 0, 0, 0, 120),
                        StopReason.TOOL_USE,
                        null));
        Agent worker =
                Agent.builder(workerModel).tool(signal).maxTotalTokens(10_000).build();
        Subagents subagents =
                Subagents.builder().agent("worker", "Worker", worker).build();
        ChatModel coordinator = new ChatModel() {
            final ModelInfo info = new ModelInfo("test", "coord", 128_000, false);
            final AtomicInteger turn = new AtomicInteger();

            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                if (turn.getAndIncrement() == 0) {
                    return new Message.Assistant(
                            List.of(Content.toolCall(
                                    "c1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "worker", "task", "go"))),
                            "test",
                            "coord",
                            Usage.ZERO,
                            StopReason.TOOL_USE,
                            null);
                }
                awaitLatch(reported);
                awaitCancellation(cancel);
                return new Message.Assistant(
                        List.of(Content.text("late")), "test", "coord", Usage.ZERO, StopReason.STOP, null);
            }
        };
        Agent agent =
                Agent.builder(coordinator).plugin(subagents).maxTotalTokens(50).build();

        assertThatThrownBy(() -> agent.run("start"))
                .isInstanceOfSatisfying(
                        JiException.class,
                        error -> assertThat(error.is(JiException.Code.BUDGET_EXCEEDED))
                                .isTrue());
    }

    private static void awaitCancellation(CancellationToken cancel) {
        CountDownLatch cancelled = new CountDownLatch(1);
        try (CancellationToken.Subscription ignored = cancel.onCancel(cancelled::countDown)) {
            if (!cancel.isCancelled() && !cancelled.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for parent cancellation");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        cancel.throwIfCancelled();
    }

    private static void collectSpawnedTaskIds(List<Message> messages, Map<String, String> byAgent) {
        for (Message m : messages) {
            if (m instanceof Message.ToolResult tr
                    && Subagents.SPAWN_TOOL_NAME.equals(tr.toolName())
                    && !tr.isError()) {
                try {
                    Map<String, Object> parsed = JsonCodec.readMap(tr.text());
                    if (parsed.get("agent") instanceof String a && parsed.get("task_id") instanceof String id) {
                        byAgent.putIfAbsent(a, id);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static ChatModel blockingModel(CountDownLatch started, AtomicBoolean cancelled) {
        ModelInfo info = new ModelInfo("stub", "blocking", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                started.countDown();
                try {
                    cancel.runInterruptibly(() -> {
                        Thread.sleep(15_000);
                        return null;
                    });
                } catch (JiException e) {
                    if (e.code() == JiException.Code.ABORTED) cancelled.set(true);
                    throw e;
                }
                return assistant("late", Usage.ZERO);
            }
        };
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for concurrent subagent latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Message.Assistant assistant(String text, Usage usage) {
        return new Message.Assistant(List.of(Content.text(text)), "stub", "stub-model", usage, StopReason.STOP, null);
    }

    private static Message.Assistant toolTurn(Usage usage, Content.ToolCall... calls) {
        return new Message.Assistant(List.of(calls), "stub", "stub-model", usage, StopReason.TOOL_USE, null);
    }
}
