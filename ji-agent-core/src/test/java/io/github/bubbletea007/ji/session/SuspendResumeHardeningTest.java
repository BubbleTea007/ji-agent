package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentSession.PendingPhase;
import io.github.bubbletea007.ji.core.AgentSession.ResumeInput;
import io.github.bubbletea007.ji.core.AgentStream;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.Handoff;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.SessionState;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuspendResumeHardeningTest {

    @Test
    void secondSuspensionInAResumedRunKeepsTheCheckpointSuspended() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "read", Map.of("path", "a.txt"))
                .enqueueToolCall("c2", "read", Map.of("path", "b.txt"))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable().forTools("read").build())
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("multi-suspend");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse second = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();

            assertThat(second.isSuspended()).isTrue();
            assertThat(session.pendingExecution())
                    .get()
                    .extracting(AgentSession.PendingExecution::phase)
                    .isEqualTo(PendingPhase.SUSPENDED);
            assertThat(session.pendingExecution().orElseThrow().toolCalls())
                    .extracting(AgentSession.PendingToolCall::toolCallId)
                    .containsExactly("c2");

            AgentResponse third = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c2", Approval.Decision.approved())))
                    .complete();

            assertThat(third.text()).isEqualTo("done");
            assertThat(session.pendingExecution()).isEmpty();
        }
    }

    @Test
    void sameBatchSuspendsAgainDuringResumeInsteadOfCallingTheModel() {
        Message.Assistant twoCalls = new Message.Assistant(
                List.of(
                        Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                        Content.toolCall("c2", "read", Map.of("path", "b.txt"))),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        FauxChatModel model =
                new FauxChatModel(ModelInfo.of("test", "m")).enqueue(twoCalls).enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable().forTools("read").build())
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("same-batch");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse second = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();

            assertThat(second.isSuspended()).isTrue();
            assertThat(session.pendingExecution())
                    .get()
                    .extracting(AgentSession.PendingExecution::phase)
                    .isEqualTo(PendingPhase.SUSPENDED);
            assertThat(session.pendingExecution().orElseThrow().toolCalls())
                    .extracting(AgentSession.PendingToolCall::toolCallId)
                    .containsExactly("c2");

            AgentResponse third = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c2", Approval.Decision.approved())))
                    .complete();
            assertThat(third.text()).isEqualTo("done");
        }
    }

    @Test
    void continuationStreamIsOneShot() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "read", Map.of("path", "a.txt"))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable().forTools("read").build())
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("one-shot");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentStream stream =
                    session.submitActions(new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())));
            assertThat(stream.complete().text()).isEqualTo("done");
            assertThatThrownBy(stream::complete)
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("already consumed");
        }
    }

    @Test
    void resumedHandoffContinuesWithTheTargetAgent() {
        Message.Assistant calls = new Message.Assistant(
                List.of(
                        Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                        Content.toolCall("h1", "transfer", Map.of("reason", "specialist"))),
                "test",
                "root",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        FauxChatModel rootModel = new FauxChatModel(ModelInfo.of("test", "root")).enqueue(calls);
        FauxChatModel specialistModel =
                new FauxChatModel(ModelInfo.of("test", "specialist")).enqueueText("specialist done");
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent root = Agent.builder(rootModel)
                .tool(readTool())
                .tool(Handoff.to("transfer", "Transfer to specialist", specialist))
                .interceptor(Approval.durable().forTools("read").build())
                .toolExecutionMode(Agent.ToolExecutionMode.SEQUENTIAL)
                .build();

        try (SessionManager manager = SessionManager.builder(root, SessionStore.inMemory())
                .modelRegistry(ModelRegistry.of(rootModel, specialistModel))
                .handoffAgent("transfer", specialist)
                .build()) {
            AgentSession session = manager.open("resume-handoff");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse resumed = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();

            assertThat(resumed.text()).isEqualTo("specialist done");
            assertThat(session.agent()).isSameAs(specialist);
        }
    }

    @Test
    void resuspensionRetainsAnUnconsumedApprovalDecision() {
        AtomicInteger calls = new AtomicInteger();
        AgentTool<?> external = AgentTool.ofMap(
                        "external",
                        "External work",
                        Schema.object().build(),
                        (args, ctx) -> calls.getAndIncrement() == 0
                                ? ToolResult.suspended("waiting for external input")
                                : ToolResult.text("external done"))
                .sequential();
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "external", Map.of())
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(external)
                .interceptor(Approval.durable().forTools("external").build())
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("retain-decision");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse second = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();
            assertThat(second.isSuspended()).isTrue();

            AgentResponse third = session.submitActions(ResumeInput.empty()).complete();
            assertThat(third.text()).isEqualTo("done");
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void handoffStateRestoresAcrossReopenAndRecovery() {
        SessionStore store = SessionStore.inMemory();
        SessionLog log = new SessionLog(
                "sticky-handoff", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);
        log.append(Message.user("go"));
        FauxChatModel specialistModel = new FauxChatModel(ModelInfo.of("test", "specialist")).enqueueText("handled");
        Agent specialist = Agent.of(specialistModel, "Specialist");
        Agent triage = Agent.of(new FauxChatModel(ModelInfo.of("test", "triage")), "Triage");
        log.persistState(SessionState.fromAgent(triage).withActiveAgent("specialist"));

        try (SessionManager manager = SessionManager.builder(triage, store)
                .modelRegistry(ModelRegistry.of(specialistModel))
                .handoffAgent("specialist", specialist)
                .build()) {
            AgentSession opened = manager.open("sticky-handoff");
            assertThat(opened.agent()).isSameAs(specialist);

            AgentResponse recovered = opened.recover().complete();
            assertThat(recovered.text()).isEqualTo("handled");
            assertThat(manager.entries("sticky-handoff"))
                    .anySatisfy(entry -> assertThat(entry)
                            .isInstanceOfSatisfying(
                                    SessionEntry.State.class,
                                    state -> assertThat(state.state().activeAgent())
                                            .isEqualTo("specialist")));

            opened.close();
            AgentSession reopened = manager.open("sticky-handoff");
            assertThat(reopened.agent()).isSameAs(specialist);
            reopened.close();
        }
    }

    @Test
    void forkRejectsUnstableBoundariesBeforeWriting() {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "Root");
        SessionStore store = SessionStore.inMemory();
        SessionLog seed =
                new SessionLog("write-guard", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);
        seed.append(Message.user("go"));
        seed.appendEntry((id, parent, ts) -> new SessionEntry.Message(
                id,
                parent,
                ts,
                new Message.Assistant(
                        List.of(Content.toolCall("c1", "read", Map.of())),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null)));
        String unstable = seed.leafId();
        try (SessionManager manager = SessionManager.builder(agent, store).build()) {
            AgentSession session = manager.open("write-guard");
            int before = manager.entries("write-guard").size();

            assertThatThrownBy(() -> manager.fork(session, unstable, "fork-target"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("unstable boundary");
            assertThat(store.load("fork-target")).isEmpty();
            assertThat(manager.entries("write-guard")).hasSize(before);
        }
    }

    @Test
    void unknownPersistedHandoffAgentFailsFastOnOpen() {
        SessionStore store = SessionStore.inMemory();
        Agent triage = Agent.of(new FauxChatModel(ModelInfo.of("test", "triage")), "Triage");
        SessionLog log = new SessionLog(
                "unknown-state", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);
        log.append(Message.user("go"));
        log.persistState(SessionState.fromAgent(triage).withActiveAgent("missing"));

        try (SessionManager manager = SessionManager.builder(triage, store).build()) {
            assertThatThrownBy(() -> manager.open("unknown-state"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("Unknown persisted handoff target");
        }
    }

    @Test
    void legacyHandoffMarkerIsIgnoredOnOpen() {
        SessionStore store = SessionStore.inMemory();
        SessionLog log = new SessionLog(
                "unknown-handoff", store, new ReentrantLock(), null, List.of(), List.of(), null, null, null);
        log.append(Message.user("go"));
        log.appendEntry((id, parent, ts) -> new SessionEntry.Custom(
                id,
                parent,
                ts,
                "ji.handoff",
                io.github.bubbletea007.ji.ai.JsonCodec.obj("count", 1, "target", "missing")));
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "triage")).enqueueText("done");
        Agent triage = Agent.of(model, "Triage");

        try (SessionManager manager = SessionManager.builder(triage, store).build();
                AgentSession session = manager.open("unknown-handoff")) {
            assertThat(session.agent()).isSameAs(triage);
            assertThat(session.recover().complete().text()).isEqualTo("done");
        }
    }

    @Test
    void externalAppendUsageIsRejectedWhileSessionIsRunning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        AgentTool<?> blocking =
                AgentTool.ofMap("block", "Block until released", Schema.object().build(), (args, ctx) -> {
                    started.countDown();
                    release.acquireUninterruptibly();
                    return ToolResult.text("done");
                });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "block", Map.of())
                .enqueueText("done");
        Agent agent = Agent.builder(model).tool(blocking).build();

        try (SessionManager manager =
                        SessionManager.builder(agent, SessionStore.inMemory()).build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = manager.open("running-usage");
            Future<AgentResponse> future = executor.submit(() -> session.run("go"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() ->
                            manager.appendUsage("running-usage", "external", "test", "m", new Usage(1, 1, 0, 0, 0, 2)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("running");

            release.release();
            assertThat(future.get(10, TimeUnit.SECONDS).text()).isEqualTo("done");
        } finally {
            release.release();
        }
    }

    @Test
    void navigateToRootIgnoresAnUnknownPendingHandoffOnTheOldBranch() {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "Root");
        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("navigate-root-pending");
            manager.appendCustom("navigate-root-pending", "ji.handoff", Map.of("count", 1, "target", "missing"));

            assertThat(manager.navigate(session, null)).isTrue();
            assertThat(manager.entries("navigate-root-pending")).anyMatch(SessionEntry.BranchSummary.class::isInstance);
            assertThat(session.agent()).isSameAs(agent);
        }
    }

    @Test
    void navigateToRootIgnoresAnUnknownPersistedHandoffOnTheOldBranch() {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "Root");
        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("navigate-root-state");
            session.setState(SessionState.fromAgent(agent).withActiveAgent("missing"));

            assertThat(manager.navigate(session, null)).isTrue();
            assertThat(session.agent()).isSameAs(agent);
            assertThat(session.state().activeAgent()).isNull();
        }
    }

    @Test
    void suspendedExternalUsageAndCompactionAreRetainedBySubmitActions() {
        AgentTool<?> external = AgentTool.ofMap(
                "external",
                "External work",
                Schema.object().build(),
                (args, ctx) -> ToolResult.suspended("waiting", Map.of("token", "x")));
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "external", Map.of())
                .enqueueText("done");
        Agent agent = Agent.builder(model).tool(external).build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("external-interval");
            assertThat(session.run("go").isSuspended()).isTrue();

            manager.appendUsage("external-interval", "external", "test", "m", usage(4));
            manager.compact(
                    session,
                    new Compaction(
                            "external summary",
                            0,
                            0,
                            usage(3),
                            io.github.bubbletea007.ji.ai.JsonCodec.obj("provider", "test", "modelId", "m")));

            session.submitActions(ResumeInput.empty());

            AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
            assertThat(pending.phase()).isEqualTo(PendingPhase.INTERRUPTED);
            assertThat(pending.runUsageByKey())
                    .containsEntry(new io.github.bubbletea007.ji.core.UsageKey("external", "test", "m"), usage(4))
                    .containsEntry(new io.github.bubbletea007.ji.core.UsageKey("compaction", "test", "m"), usage(3));

            SessionCheckpoint claimed = latestCheckpoint(manager, "external-interval");
            assertThat(claimed.phase()).isEqualTo(SessionCheckpoint.Phase.CLAIMED);
            assertThat(claimed.runUsageByKey()).containsAllEntriesOf(pending.runUsageByKey());
        }
    }

    @Test
    void idleExternalUsageIsNotCountedByTheNextRun() {
        Usage nextUsage = usage(5);
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueText("first")
                .enqueue(new Message.Assistant(
                        List.of(Content.text("next")), "test", "m", nextUsage, StopReason.STOP, null));
        Agent agent = Agent.of(model, "sys");

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("idle-interval");
            assertThat(session.run("first").text()).isEqualTo("first");

            manager.appendUsage("idle-interval", "external", "test", "m", usage(4));
            manager.compact(
                    session,
                    new Compaction(
                            "idle summary",
                            0,
                            0,
                            usage(3),
                            io.github.bubbletea007.ji.ai.JsonCodec.obj("provider", "test", "modelId", "m")));

            AgentResponse response = session.run("next");

            assertThat(response.text()).isEqualTo("next");
            assertThat(response.usage()).isEqualTo(nextUsage);
            assertThat(manager.totalUsage("idle-interval").totalTokens()).isGreaterThanOrEqualTo(12);
        }
    }

    @Test
    void parallelSuspensionsKeepPerToolCallMetadataPrefixes() {
        AgentTool<?> first = AgentTool.ofMap(
                "first",
                "First",
                Schema.object().build(),
                (args, ctx) -> ToolResult.suspended("waiting", Map.of("k", "v1")));
        AgentTool<?> second = AgentTool.ofMap(
                "second",
                "Second",
                Schema.object().build(),
                (args, ctx) -> ToolResult.suspended("waiting", Map.of("k", "v2")));
        Message.Assistant calls = new Message.Assistant(
                List.of(Content.toolCall("c1", "first", Map.of()), Content.toolCall("c2", "second", Map.of())),
                "test",
                "m",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueue(calls);
        List<AgentEvent> events = new ArrayList<>();
        Agent agent = Agent.builder(model)
                .tool(first)
                .tool(second)
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .onEvent(events::add)
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("parallel-suspend");
            assertThat(session.run("go").isSuspended()).isTrue();

            SessionCheckpoint checkpoint = latestCheckpoint(manager, "parallel-suspend");
            assertThat(checkpoint.metadata())
                    .containsEntry("c1.k", "v1")
                    .containsEntry("c2.k", "v2")
                    .hasSize(2);
            List<AgentEvent.ToolExecutionEnd> ends = events.stream()
                    .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                    .map(AgentEvent.ToolExecutionEnd.class::cast)
                    .toList();
            assertThat(ends).hasSize(2);
            assertThat(ends).extracting(end -> end.toolCall().id()).containsExactlyInAnyOrder("c1", "c2");
            assertThat(ends)
                    .allSatisfy(end -> assertThat(end.result().isSuspended()).isTrue());
        }
    }

    private static SessionCheckpoint latestCheckpoint(SessionManager manager, String sessionId) {
        List<SessionEntry> entries = manager.entries(sessionId);
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof SessionEntry.Checkpoint checkpoint) return checkpoint.checkpoint();
        }
        throw new AssertionError("No checkpoint");
    }

    private static Usage usage(long totalTokens) {
        return new Usage(0, 0, 0, 0, 0, totalTokens);
    }

    @Test
    void reusedToolCallIdInANewTurnRequiresFreshApproval() {
        AtomicInteger calls = new AtomicInteger();
        AgentTool<?> read = AgentTool.ofMap(
                "read",
                "Read",
                Schema.object().required("path", Schema.string("path")).build(),
                (args, ctx) -> {
                    calls.incrementAndGet();
                    return ToolResult.text("content");
                });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "read", Map.of("path", "a.txt"))
                .enqueueToolCall("c1", "read", Map.of("path", "a.txt"))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(read)
                .interceptor(Approval.durable().forTools("read").build())
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("reused-call");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse second = session.submitActions(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();
            assertThat(second.isSuspended()).isTrue();
            assertThat(calls).hasValue(1);

            AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
            assertThat(pending.phase()).isEqualTo(PendingPhase.SUSPENDED);
            assertThat(pending.toolCalls())
                    .extracting(AgentSession.PendingToolCall::toolCallId)
                    .containsExactly("c1");

            AgentResponse third = session.submitActions(
                            new ResumeInput(List.of(Message.toolResult("c1", "read", "external", false)), Map.of()))
                    .complete();
            assertThat(third.text()).isEqualTo("done");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void submitActionsIgnoresStaleToolResultsAndRejectsDeniedResultConflicts() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "read", Map.of("path", "a.txt"))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable().forTools("read").build())
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("stale-result");
            assertThat(session.run("go").isSuspended()).isTrue();
            int before = manager.entries("stale-result").size();

            assertThatThrownBy(() -> session.submitActions(new ResumeInput(
                            List.of(Message.toolResult("c1", "read", "conflict", false)),
                            Map.of("c1", Approval.Decision.deniedAndTerminate("no")))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Conflicting ResumeInput");
            assertThat(manager.entries("stale-result")).hasSize(before);

            AgentResponse response = session.submitActions(new ResumeInput(
                            List.of(Message.toolResult("old", "read", "stale", false)),
                            Map.of("c1", Approval.Decision.approved())))
                    .complete();
            assertThat(response.text()).isEqualTo("done");
            assertThat(session.messages())
                    .noneMatch(message -> message instanceof Message.ToolResult result
                            && result.toolCallId().equals("old"));
        }
    }

    @Test
    void recoverAndSubmitActionsFailFastWhileTheSessionIsRunning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        AgentTool<?> blocking =
                AgentTool.ofMap("block", "Block until released", Schema.object().build(), (args, ctx) -> {
                    started.countDown();
                    release.acquireUninterruptibly();
                    return ToolResult.text("done");
                });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "block", Map.of())
                .enqueueText("done");
        Agent agent = Agent.builder(model).tool(blocking).build();

        try (SessionManager manager =
                        SessionManager.builder(agent, SessionStore.inMemory()).build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession session = manager.open("running-guard");
            Future<AgentResponse> future = executor.submit(() -> session.run("go"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            int before = manager.entries("running-guard").size();

            assertThatThrownBy(session::recover)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");
            assertThatThrownBy(() -> session.submitActions(ResumeInput.empty()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");
            assertThat(manager.entries("running-guard")).hasSize(before);

            release.release();
            assertThat(future.get(10, TimeUnit.SECONDS).text()).isEqualTo("done");
        } finally {
            release.release();
        }
    }

    private static AgentTool<?> readTool() {
        return AgentTool.ofMap(
                "read",
                "Read a file",
                Schema.object().required("path", Schema.string("path")).build(),
                (args, ctx) -> ToolResult.text("content"));
    }
}
