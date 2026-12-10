package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Compaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiSessionTest {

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
                        Message.user("C".repeat(200))))) {
            assertThat(s.stream("next").onEvent(evs::add).complete().text()).isEqualTo("Recovered ok");
        }
        assertThat(evs)
                .filteredOn(e -> e instanceof AgentEvent.MessageStart(Message.Assistant ignored))
                .hasSize(1);

        // Overflow detection guards against false-positive prefixed codes while catching body-size limits
        assertThat(Compactor.isContextOverflow(new JiException(JiException.Code.PROVIDER, "plugin_request_too_large")))
                .isFalse();
        assertThat(Compactor.isContextOverflow(
                        new JiException(JiException.Code.PROVIDER, "decoded body exceeds 50331648 bytes")))
                .isTrue();

        // CJK-aware token estimation, TOOL_ERROR preservation in summary prompt, and ThinkingLevel.OFF on summarizer
        assertThat(Compactor.estimateTextTokens("你好世界测试文本")).isGreaterThan(Compactor.estimateTextTokens("abcdefgh"));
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
            assertThat(((Message.User) req.context().messages().getFirst()).text())
                    .contains("TOOL_ERROR deploy: permission denied");
        });
    }

    @Test
    void sessionWireFormatPreservesUnknownEntriesExplicitTombstonesHeaderTypeAndContextEdits() {
        // 1. SessionHeader carries "type":"session" via Jackson without Java type field
        SessionHeader header = SessionHeader.create("s-wire", "/tmp/work", "s-parent");
        String headerJson = JsonCodec.write(header);
        assertThat(headerJson).contains("\"type\":\"session\"").contains("\"version\":1");
        assertThat(JsonCodec.read(headerJson, SessionHeader.class)).isEqualTo(header);

        // 2. Explicit null tombstones on ContextEdit and Label
        assertThat(JsonCodec.write(new SessionEntry.ContextEdit("e1", null, null, "t1", null)))
                .contains("\"replacement\":null");
        assertThat(JsonCodec.write(new SessionEntry.Label("l1", "e1", null, "t1", null)))
                .contains("\"label\":null");

        // 3. Unknown future entry keeps DAG intact and round-trips losslessly on fork
        SessionStore store = SessionStore.inMemory();
        SessionEntry m1 = new SessionEntry.Message("n1", null, null, Message.user("hello"));
        String futureJson =
                "{\"type\":\"voice_note\",\"id\":\"n2\",\"parentId\":\"n1\",\"timestamp\":\"2026-01-01T00:00:00+08:00\",\"durationMs\":3200}";
        SessionEntry unknown = JsonCodec.read(futureJson, SessionEntry.class);
        assertThat(unknown).isInstanceOfSatisfying(SessionEntry.Unknown.class, u -> {
            assertThat(u.rawType()).isEqualTo("voice_note");
            assertThat(u.extra()).containsEntry("durationMs", 3200);
        });
        assertThat(JsonCodec.write(unknown)).contains("\"type\":\"voice_note\"").contains("\"durationMs\":3200");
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
}
