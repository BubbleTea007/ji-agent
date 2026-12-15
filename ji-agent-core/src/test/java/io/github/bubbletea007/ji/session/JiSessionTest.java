package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;
import io.github.bubbletea007.ji.core.Compactor;
import io.github.bubbletea007.ji.core.Handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiSessionTest {

    @Test
    void sessionListenerErrorsRouteToAgentFallbackOrExplicitHandlers() {
        List<Throwable> agentErrors = new ArrayList<>();
        Agent agent =
                Agent.builder(new FauxChatModel()).onError(agentErrors::add).build();
        SessionEvent.Listener faulty = event -> {
            throw new RuntimeException("session listener boom");
        };

        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .onEvent(faulty)
                .build()) {
            manager.open("fallback").close();
        }
        assertThat(agentErrors).isNotEmpty().allMatch(RuntimeException.class::isInstance);

        List<String> routed = new ArrayList<>();
        agentErrors.clear();
        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .onEvent(faulty)
                .onError(error -> {
                    routed.add("first");
                    throw new RuntimeException("diagnostic boom");
                })
                .onError(error -> routed.add("second"))
                .build()) {
            manager.open("explicit").close();
        }
        assertThat(routed).contains("first", "second");
        assertThat(agentErrors).isEmpty();
    }

    @Test
    void appendOnlyTreeStateRestorationBranchingLabelsForkAndSessionInterceptors() {
        FauxChatModel modelA = new FauxChatModel(ModelInfo.of("test", "model-a")).enqueueText("A1");
        FauxChatModel modelB = new FauxChatModel(ModelInfo.of("test", "model-b"))
                .enqueueText("B1")
                .enqueueText("B2");
        SessionStore store = SessionStore.inMemory();
        List<String> events = new ArrayList<>();
        AtomicBoolean vetoFirstReset = new AtomicBoolean(true);

        SessionInterceptor interceptors = SessionInterceptor.aroundNavigate((call, next) -> next.proceed(
                        call.withSummary("Hook branch summary", null).withDetails(Map.of("src", "hook"))))
                .andThen(SessionInterceptor.aroundReset(
                        (call, next) -> !vetoFirstReset.getAndSet(false) && next.proceed(call)));

        Agent agent = Agent.of(modelA, "Prompt A");
        try (SessionManager manager = SessionManager.builder(agent, store)
                .modelRegistry(ModelRegistry.of(modelA, modelB))
                .interceptor(interceptors)
                .onEvent(e -> {
                    switch (e) {
                        case SessionEvent.Started(var s, var r) -> events.add("start:" + s.id() + ":" + r);
                        case SessionEvent.StateChanged(var id, var ignored, var cur, var src) ->
                            events.add("state:" + id + ":" + cur.model().info().id() + ":" + src);
                        case SessionEvent.Forked(var ignoredSrc, var forked, var ignoredFrom) ->
                            events.add("fork:" + forked.id());
                        case SessionEvent.Renamed(var ignored, var name) -> events.add("rename:" + name);
                        case SessionEvent.Reset(var id) -> events.add("reset:" + id);
                        default -> {}
                    }
                })
                .build()) {
            try (AgentSession s = manager.open("s1")) {
                s.run("first");
                String checkpoint = manager.leafId("s1");
                s.setModel(modelB);
                s.setThinkingLevel(ThinkingLevel.HIGH);
                s.run("second");
                String leaf = manager.leafId("s1");

                manager.rename(s, "Demo Session");
                assertThat(manager.sessionName("s1")).contains("Demo Session");
                manager.appendLabel("s1", checkpoint, "cp-1");
                assertThat(manager.label("s1", checkpoint)).contains("cp-1");
                manager.appendUsage("s1", "classifier", "test", "model-a", new Usage(10, 5, 0, 0, 0, 15));
                assertThat(manager.totalUsage("s1").totalTokens()).isGreaterThanOrEqualTo(15);

                // Fork preserves State restoration, fork event ordering, and labels targeting branch entries
                try (AgentSession forked = manager.fork(s, leaf, "s1-fork")) {
                    assertThat(forked.model()).isSameAs(modelB);
                    assertThat(forked.thinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
                    assertThat(manager.label("s1-fork", checkpoint)).contains("cp-1");
                }

                // Navigate records BranchSummary with fromId, fromInterceptor, details and restores branch state
                assertThat(manager.navigate(s, checkpoint)).isTrue();
                SessionEntry.BranchSummary bs =
                        (SessionEntry.BranchSummary) manager.entries("s1").getLast();
                assertThat(bs.fromId()).isNotBlank();
                assertThat(bs.fromInterceptor()).isTrue();
                assertThat(bs.details()).containsEntry("src", "hook");
                assertThat(s.model()).isSameAs(modelA);

                // Vetoed reset preserves queued messages; second reset succeeds
                s.followUp("keep-me");
                assertThat(s.reset()).isFalse();
                assertThat(s.hasQueuedMessages()).isTrue();
                assertThat(s.reset()).isTrue();
                assertThat(s.messages()).isEmpty();
                assertThat(s.hasQueuedMessages()).isFalse();
            }

            // Reopen restores state and iterative tree() succeeds
            assertThat(manager.tree("s1")).isNotEmpty();
        }

        int forkStart = events.indexOf("start:s1-fork:FORK");
        int forkRestore = events.indexOf("state:s1-fork:model-b:RESTORE");
        int forkEvent = events.indexOf("fork:s1-fork");
        assertThat(forkStart).isGreaterThanOrEqualTo(0);
        assertThat(forkRestore).isGreaterThan(forkStart);
        assertThat(forkEvent).isGreaterThan(forkRestore);
        assertThat(events).contains("rename:Demo Session", "reset:s1");
    }

    @Test
    void compactorRunsSessionInterceptorBeforeSummarizerEmitsCompactFailedAndRecoversOverflow() {
        // 1. Vetoing SessionInterceptor prevents summarizer LLM call completely
        FauxChatModel vetoSummarizer = new FauxChatModel().enqueueText("Should never be called");
        FauxChatModel main1 = new FauxChatModel().enqueueText("R1").enqueueText("R2");
        Agent agent1 = Agent.builder(main1)
                .interceptor(Compactor.of(vetoSummarizer, 10, 20).withContextWindow(40))
                .build();
        try (SessionManager mgr = SessionManager.builder(agent1, SessionStore.inMemory())
                        .interceptor(SessionInterceptor.aroundCompact((call, next) -> Optional.empty()))
                        .build();
                AgentSession s = mgr.open("veto-compact")) {
            s.run("A".repeat(120));
            s.run("B".repeat(120));
            assertThat(vetoSummarizer.requests()).isEmpty();
            assertThat(s.messages())
                    .noneMatch(m -> m instanceof Message.User u && u.text().contains("[Conversation summary]"));
        }

        // 2. Summarizer failure emits SessionEvent.CompactFailed
        FauxChatModel failingSummarizer = new FauxChatModel().onRequest((c, o) -> {
            throw new JiException(JiException.Code.PROVIDER, "summarizer down");
        });
        AtomicReference<Throwable> failedEvent = new AtomicReference<>();
        Agent agent2 = Agent.builder(new FauxChatModel().enqueueText("R1").enqueueText("unused"))
                .interceptor(Compactor.of(failingSummarizer, 10, 20).withContextWindow(40))
                .build();
        try (SessionManager mgr = SessionManager.builder(agent2, SessionStore.inMemory())
                        .onEvent(e -> {
                            if (e instanceof SessionEvent.CompactFailed cf) failedEvent.set(cf.error());
                        })
                        .build();
                AgentSession s = mgr.open("fail-compact")) {
            s.run("A".repeat(120));
            assertThatThrownBy(() -> s.run("B".repeat(120))).isInstanceOf(JiException.class);
            assertThat(failedEvent.get()).hasMessageContaining("summarizer down");
        }

        // 3. Overflow auto-compact-and-retry emits ONE MessageStart and preserves history on consecutive compactions
        FauxChatModel okSummarizer = new FauxChatModel().enqueueText("Recovered summary.");
        int[] attempts = {0};
        FauxChatModel overflowModel = new FauxChatModel().onRequest((c, o) -> {
            if (attempts[0]++ == 0) throw new JiException(JiException.Code.PROVIDER, "input is too long");
            return new FauxChatModel().assistantText("Recovered ok");
        });
        Agent agent3 = Agent.builder(overflowModel)
                .interceptor(Compactor.of(okSummarizer, 10, 20).withContextWindow(100_000))
                .build();
        List<AgentEvent> evs = new ArrayList<>();
        try (AgentSession s = agent3.newSession(
                "overflow-1",
                List.of(
                        Message.user("A".repeat(200)),
                        Message.assistant("B".repeat(200)),
                        Message.user("C".repeat(200)),
                        Message.assistant("D".repeat(200))))) {
            assertThat(s.stream("next").onEvent(evs::add).complete().text()).isEqualTo("Recovered ok");
        }
        assertThat(evs)
                .filteredOn(e -> e instanceof AgentEvent.MessageStart(Message.Assistant ignored))
                .hasSize(1);

        // CJK-aware token estimation, TOOL_ERROR preservation in summary prompt, and ThinkingLevel.OFF on summarizer
        FauxChatModel captureSummarizer = new FauxChatModel().enqueueText("Kept error context.");
        Compactor comp = Compactor.of(captureSummarizer, 10, 5);
        List<Message> withErr = List.of(
                Message.user("run deploy"),
                new Message.Assistant(
                        List.of(Content.toolCall("tc1", "deploy", Map.of())),
                        "test",
                        "m",
                        Usage.ZERO,
                        io.github.bubbletea007.ji.ai.StopReason.TOOL_USE,
                        null),
                Message.toolResult("tc1", "deploy", "permission denied", true),
                Message.user("try again"));
        comp.compact(withErr);
        assertThat(captureSummarizer.requests()).singleElement().satisfies(req -> {
            assertThat(req.options().thinkingLevel()).isEqualTo(ThinkingLevel.OFF);
            assertThat(((Message.User) req.prompt().messages().getFirst()).text())
                    .contains("TOOL_ERROR deploy: permission denied");
        });
    }

    @Test
    void sessionWireFormatPreservesUnknownEntriesExplicitTombstonesHeaderTypeAndContextEdits() {
        // 1. SessionHeader carries "type":"session" without leaking Jackson annotations
        SessionHeader header = SessionHeader.create("s-wire", "/tmp/work", "s-parent");
        String headerJson = header.toJson();
        assertThat(headerJson).contains("\"type\":\"session\"").contains("\"version\":1");
        assertThat(SessionHeader.fromJson(headerJson)).isEqualTo(header);

        // 2. Explicit null tombstones on ContextEdit and Label
        assertThat(new SessionEntry.ContextEdit("e1", null, null, "t1", null).toJson())
                .contains("\"replacement\":null");
        assertThat(new SessionEntry.Label("l1", "e1", null, "t1", null).toJson())
                .contains("\"label\":null");

        // 3. Unknown future entry keeps DAG intact and round-trips losslessly on fork
        SessionStore store = SessionStore.inMemory();
        SessionEntry m1 = new SessionEntry.Message("n1", null, null, Message.user("hello"));
        String futureJson =
                "{\"type\":\"voice_note\",\"id\":\"n2\",\"parentId\":\"n1\",\"timestamp\":\"2026-01-01T00:00:00+08:00\",\"durationMs\":3200}";
        SessionEntry unknown = SessionEntry.fromJson(futureJson);
        assertThat(unknown).isInstanceOfSatisfying(SessionEntry.Unknown.class, u -> {
            assertThat(u.rawType()).isEqualTo("voice_note");
            assertThat(u.extra()).containsEntry("durationMs", 3200);
        });
        assertThat(unknown.toJson()).contains("\"type\":\"voice_note\"").contains("\"durationMs\":3200");
        SessionEntry m3 = new SessionEntry.Message("n3", "n2", null, Message.assistant("world"));
        store.appendAll("future-1", List.of(m1, unknown, m3));

        try (SessionManager manager = SessionManager.of(Agent.of(new FauxChatModel().enqueueText("next")), store);
                AgentSession session = manager.open("future-1")) {
            assertThat(session.messages()).hasSize(2);
            manager.appendContextEdit("future-1", "n1", List.of(Content.text("[REDACTED]")));
            assertThat(((Message.User) manager.projectContext("future-1").getFirst()).text())
                    .isEqualTo("[REDACTED]");

            // Keep-from-0 second compaction retains entries rather than dropping them
            manager.compact(session, new Compaction("s1", 1, 10, null, null));
            manager.compact(session, new Compaction("s2", 0, 10, null, null));
            assertThat(manager.projectContext("future-1")).hasSizeGreaterThanOrEqualTo(2);

            try (AgentSession forked = manager.fork(session, "n3", "future-fork")) {
                assertThat(forked.messages()).hasSize(2);
                assertThat(store.load("future-fork")).element(1).isInstanceOf(SessionEntry.Unknown.class);
            }
        }
    }

    @Test
    void handoffStatePersistsAcrossReopenAndRestoresOnBranchNavigation() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"))
                .enqueueText("Triage hi")
                .enqueueToolCall("h1", "transfer_to_billing", Map.of("reason", "refund"));
        FauxChatModel billingModel = new FauxChatModel(ModelInfo.of("test", "billing"))
                .enqueueText("Billing handled")
                .enqueueText("Billing follow-up");

        Agent billing = Agent.of(billingModel, "Billing specialist");
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage router")
                .tool(Handoff.to("transfer_to_billing", "Transfer to billing", billing))
                .build();

        SessionStore store = SessionStore.inMemory();
        String preHandoff;
        try (SessionManager mgr = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, billingModel))
                        .handoffAgent("transfer_to_billing", billing)
                        .build();
                AgentSession s = mgr.open("handoff-1")) {
            assertThat(s.run("hi").text()).isEqualTo("Triage hi");
            preHandoff = mgr.leafId("handoff-1");
            assertThat(s.run("refund").text()).isEqualTo("Billing handled");
            assertThat(s.agent()).isSameAs(billing);
            assertThat(s.systemPrompt()).isEqualTo("Billing specialist");
        }

        // Reopen on a fresh SessionManager restores the specialist Agent seamlessly
        try (SessionManager reopened = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, billingModel))
                        .handoffAgent("transfer_to_billing", billing)
                        .build();
                AgentSession s2 = reopened.open("handoff-1")) {
            assertThat(s2.agent()).isSameAs(billing);
            assertThat(s2.model()).isSameAs(billingModel);
            assertThat(s2.systemPrompt()).isEqualTo("Billing specialist");
            assertThat(s2.run("status?").text()).isEqualTo("Billing follow-up");

            // Navigating back before the handoff restores the initial triage Agent
            assertThat(reopened.navigate(s2, preHandoff)).isTrue();
            assertThat(s2.agent()).isSameAs(triage);
            assertThat(s2.model()).isSameAs(triageModel);
            assertThat(s2.systemPrompt()).isEqualTo("Triage router");
        }
    }

    @Test
    void handoffCompactionAndBranchNavigationPreserveActiveSpecialistAndSummary() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"))
                .enqueueText("Triage ready")
                .enqueueToolCall("h1", "transfer_to_billing", Map.of("reason", "invoice"));
        FauxChatModel billingModel = new FauxChatModel(ModelInfo.of("test", "billing"))
                .enqueueText("B1:" + "x".repeat(120))
                .enqueueText("B2:after-compaction");
        FauxChatModel summarizer =
                new FauxChatModel(ModelInfo.of("test", "sum")).enqueueText("Billing summary preserved.");

        Compactor compactor = Compactor.of(summarizer, 10, 20).withContextWindow(100);
        Agent billing = Agent.builder(billingModel)
                .systemPrompt("Billing specialist")
                .interceptor(compactor)
                .build();
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage router")
                .tool(Handoff.to("transfer_to_billing", "Transfer to billing", billing))
                .build();

        SessionStore store = SessionStore.inMemory();
        try (SessionManager mgr = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, billingModel))
                        .handoffAgent("transfer_to_billing", billing)
                        .build();
                AgentSession s = mgr.open("hc-1")) {
            s.run("hello");
            String preHandoff = mgr.leafId("hc-1");

            // Turn 2 hands off to billing (below threshold); turn 3 crosses threshold and triggers compaction once.
            s.run("invoice issue " + "a".repeat(80));
            assertThat(s.agent()).isSameAs(billing);
            assertThat(summarizer.requests()).isEmpty();

            s.run("confirm refund " + "b".repeat(160));
            assertThat(summarizer.requests()).hasSize(1);
            assertThat(s.agent()).isSameAs(billing);
            assertThat(s.messages())
                    .anyMatch(m -> m instanceof Message.User u && u.text().contains("Billing summary preserved."));

            // Forking from the compacted leaf preserves both active specialist and summary.
            String compactedLeaf = mgr.leafId("hc-1");
            try (AgentSession forked = mgr.fork(s, compactedLeaf, "hc-1-fork")) {
                assertThat(forked.agent()).isSameAs(billing);
                assertThat(forked.messages())
                        .anyMatch(m -> m instanceof Message.User u && u.text().contains("Billing summary preserved."));
            }

            // Navigating back before handoff restores triage seamlessly.
            assertThat(mgr.navigateWithSummary(s, preHandoff, "Tried billing branch", null))
                    .isTrue();
            assertThat(s.agent()).isSameAs(triage);
        }
    }

    @Test
    void sessionEntryCodecRoundTripsAllPolymorphicEntryTypes() {
        java.time.Instant ts = java.time.Instant.parse("2026-06-01T12:00:00Z");
        io.github.bubbletea007.ji.ai.Usage usage = new io.github.bubbletea007.ji.ai.Usage(10, 5, 2, 1, 3, 15);
        io.github.bubbletea007.ji.core.SessionState.Snapshot snap =
                new io.github.bubbletea007.ji.core.SessionState.Snapshot(
                        "openai",
                        "gpt-5",
                        io.github.bubbletea007.ji.ai.ThinkingLevel.HIGH,
                        "sys",
                        Set.of("read"),
                        "spec");

        List<SessionEntry> samples = List.of(
                new SessionEntry.Message("e1", null, ts, Message.system("be kind")),
                new SessionEntry.Message(
                        "e2",
                        "e1",
                        ts,
                        Message.user(List.of(Content.text("look"), Content.image("aW1n", "image/png")))),
                new SessionEntry.Message(
                        "e3",
                        "e2",
                        ts,
                        new Message.Assistant(
                                List.of(
                                        Content.thinking("hmm"),
                                        Content.text("calling"),
                                        Content.toolCall("tc1", "lookup", Map.of("k", "v"))),
                                "openai",
                                "gpt-5",
                                usage,
                                io.github.bubbletea007.ji.ai.StopReason.TOOL_USE,
                                null)),
                new SessionEntry.Message(
                        "e4", "e3", ts, Message.toolResult("tc1", "lookup", List.of(Content.text("ok")), false)),
                new SessionEntry.Compaction("e5", "e4", ts, "sum", "e4", 42, usage, Map.of("k", "v"), snap, true),
                new SessionEntry.BranchSummary("e6", "e2", ts, "e5", "branch sum", usage, Map.of("b", 1), false),
                new SessionEntry.ContextEdit(
                        "e7", "e6", ts, "e2", List.of(Content.text("redacted"), Content.image("YWJj", "image/png"))),
                new SessionEntry.ContextEdit("e8", "e7", ts, "e3", null),
                new SessionEntry.Custom("e9", "e8", ts, "my_ext", Map.of("flag", true)),
                new SessionEntry.CustomMessage(
                        "e10",
                        "e9",
                        ts,
                        "note",
                        List.of(Content.text("memo"), Content.image("ZGVm", "image/png")),
                        Map.of("src", "ui")),
                new SessionEntry.State("e11", "e10", ts, snap),
                new SessionEntry.Label("e12", "e11", ts, "e2", "checkpoint"),
                new SessionEntry.Info("e13", "e12", ts, "My Session"),
                new SessionEntry.UsageRecord("e14", "e13", ts, "tool:sub", "openai", "gpt-5", usage),
                new SessionEntry.Unknown("future_v9", "e15", "e14", ts, Map.of("extra", 7)));

        for (SessionEntry original : samples) {
            String json = original.toJson();
            SessionEntry restored = SessionEntry.fromJson(json);
            assertThat(restored).isEqualTo(original);
        }

        // Polymorphic domain types placed inside untyped Map<String, Object> must still emit role/type discriminators.
        String wrappedJson = io.github.bubbletea007.ji.ai.JsonCodec.write(
                Map.of("message", Message.user("hi"), "blocks", List.of(Content.text("ok"))));
        assertThat(wrappedJson).contains("\"role\":\"user\"").contains("\"type\":\"text\"");

        // Corrupt timestamps in both SessionHeader and SessionEntry must throw JiException(INVALID_JSON).
        assertThatThrownBy(() -> SessionHeader.fromJson(
                        "{\"type\":\"session\",\"version\":1,\"id\":\"s1\",\"timestamp\":\"not-a-date\"}"))
                .isInstanceOfSatisfying(
                        io.github.bubbletea007.ji.ai.JiException.class,
                        e -> assertThat(e.code())
                                .isEqualTo(io.github.bubbletea007.ji.ai.JiException.Code.INVALID_JSON));
        assertThatThrownBy(() -> SessionEntry.fromJson(
                        "{\"type\":\"session_info\",\"id\":\"e1\",\"timestamp\":\"not-a-date\",\"name\":\"x\"}"))
                .isInstanceOfSatisfying(
                        io.github.bubbletea007.ji.ai.JiException.class,
                        e -> assertThat(e.code())
                                .isEqualTo(io.github.bubbletea007.ji.ai.JiException.Code.INVALID_JSON));
    }

    @Test
    void handoffResetPersistsInitialAgentAcrossReopenAndForkPreservesSourceCwd() {
        FauxChatModel triageModel = new FauxChatModel(ModelInfo.of("test", "triage"))
                .enqueueToolCall("h1", "transfer_to_billing", Map.of("reason", "refund"));
        FauxChatModel billingModel = new FauxChatModel(ModelInfo.of("test", "billing")).enqueueText("Handled.");
        Agent billing = Agent.builder(billingModel).systemPrompt("Billing").build();
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage")
                .tool(Handoff.to("transfer_to_billing", "Billing", billing))
                .build();

        SessionStore store = SessionStore.inMemory();
        List<io.github.bubbletea007.ji.core.SessionState> observedStates = new ArrayList<>();
        try (SessionManager mgr = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, billingModel))
                        .handoffAgent("transfer_to_billing", billing)
                        .cwd("/manager/default")
                        .build();
                AgentSession s = mgr.open("reset-1", "/custom/session/cwd", null)) {
            s.onStateChange((prev, next) -> observedStates.add(next));
            s.run("refund please");
            assertThat(s.agent()).isSameAs(billing);

            // Fork must inherit source session cwd rather than manager default cwd.
            try (AgentSession forked = mgr.fork(s, mgr.leafId("reset-1"), "reset-1-fork")) {
                assertThat(forked.id()).isEqualTo("reset-1-fork");
                assertThat(mgr.header("reset-1-fork")).isPresent().get().satisfies(h -> {
                    assertThat(h.cwd()).isEqualTo("/custom/session/cwd");
                    assertThat(h.parentSession()).isEqualTo("reset-1");
                });
            }

            // Reset restores initial triage agent in memory, notifies state listeners, and persists it.
            assertThat(s.reset()).isTrue();
            assertThat(s.agent()).isSameAs(triage);
            assertThat(s.systemPrompt()).isEqualTo("Triage");
            assertThat(observedStates).isNotEmpty();
            assertThat(observedStates.getLast().activeAgent()).isNull();
        }

        // Reopening on a fresh SessionManager must restore triage (NOT specialist billing).
        try (SessionManager reopened = SessionManager.builder(triage, store)
                        .modelRegistry(ModelRegistry.of(triageModel, billingModel))
                        .handoffAgent("transfer_to_billing", billing)
                        .build();
                AgentSession s2 = reopened.open("reset-1")) {
            assertThat(s2.agent()).isSameAs(triage);
            assertThat(s2.model()).isSameAs(triageModel);
            assertThat(s2.systemPrompt()).isEqualTo("Triage");
        }
    }

    @Test
    void concurrentUpdateStateAndNavigateNeverDeadlock() throws Exception {
        FauxChatModel model =
                new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("one").enqueueText("two");
        Agent agent = Agent.of(model);
        SessionStore store = SessionStore.inMemory();
        try (SessionManager mgr = SessionManager.of(agent, store);
                AgentSession s = mgr.open("lock-order-1")) {
            s.run("first");
            String anchor = mgr.leafId("lock-order-1");
            s.run("second");

            var levels = io.github.bubbletea007.ji.ai.ThinkingLevel.values();
            var start = new java.util.concurrent.CountDownLatch(1);
            var err = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread t1 = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 60; i++) s.setThinkingLevel(levels[i % levels.length]);
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            });
            Thread t2 = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 60; i++) mgr.navigate(s, anchor);
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            });
            start.countDown();
            t1.join(5_000);
            t2.join(5_000);
            assertThat(t1.isAlive()).isFalse();
            assertThat(t2.isAlive()).isFalse();
            assertThat(err.get()).isNull();
        }
    }

    @Test
    void sessionManagerDeduplicatesOpenListenersAndTracksLastUpdatedAt() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("hello");
        SessionStore store = SessionStore.inMemory();
        List<AgentEvent> events = new ArrayList<>();
        java.util.function.Consumer<AgentEvent> listener = events::add;
        try (SessionManager mgr = SessionManager.of(Agent.of(model), store)) {
            AgentSession s1 = mgr.open("dedup-1", listener);
            AgentSession s2 = mgr.open("dedup-1", listener);
            assertThat(s2).isSameAs(s1);
            s1.run("hi");
            long startCount = events.stream()
                    .filter(AgentEvent.AgentStart.class::isInstance)
                    .count();
            assertThat(startCount).isEqualTo(1);
            assertThat(store.lastUpdatedAt("dedup-1")).isPresent();
        }
    }
}
