package io.github.bubbletea007.ji.eval;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionReplayTest {

    @Test
    void evalCaseSupportsMultiTurnHistoryAndGradesOnlyReplayedTurn() {
        AtomicReference<List<Message>> capturedPrompt = new AtomicReference<>();
        MockChatModel model = MockChatModel.create().onRequest((prompt, opts) -> {
            capturedPrompt.set(prompt.messages());
            return Message.assistant("Refund approved for ORD-42");
        });
        Agent agent = Agent.of(model, "You are support.");

        List<Message> history =
                List.of(Message.user("Look up order ORD-42"), Message.assistant("Order ORD-42 is delayed by 5 days."));

        Eval.Report report = Eval.suite("multi-turn")
                .target(agent)
                .addCase(Eval.Case.of(
                        "approve-refund",
                        history,
                        "Please approve my refund",
                        Grader.contains("ORD-42"),
                        Grader.withinTurns(1)))
                .run()
                .assertAllPassed();

        assertThat(report.passedCount()).isEqualTo(1);
        assertThat(capturedPrompt.get()).hasSize(3);
        assertThat(report.results().getFirst().response().newMessages()).hasSize(2);
    }

    @Test
    void sessionReplaySlicesProductionJsonlAndReplaysToolsWithoutSideEffects(@TempDir Path tempDir) throws Exception {
        // 1. Simulate a 2-turn production session persisted to JSONL
        AtomicInteger prodToolCalls = new AtomicInteger();
        MockChatModel prodModel = MockChatModel.create()
                .enqueueText("Hi! What order number?")
                .enqueueToolCalls(Content.toolCall("tc-1", "lookup_order", Map.of("id", "ORD-99")))
                .enqueueText("Wrong hallucinated answer");

        Agent prodAgent = Agent.builder(prodModel)
                .tool(AgentTool.ofMap(
                        "lookup_order",
                        "Lookup order",
                        Schema.object()
                                .required("id", Schema.string("Order ID"))
                                .build(),
                        (args, ctx) -> {
                            prodToolCalls.incrementAndGet();
                            return ToolResult.text("{\"id\":\"ORD-99\",\"status\":\"LOST\",\"amount\":128}");
                        }))
                .build();

        SessionStore store = SessionStore.inMemory();
        StringBuilder jsonl = new StringBuilder();
        try (SessionManager sm = SessionManager.of(prodAgent, store);
                AgentSession session = sm.open("prod-sess-1")) {
            session.run("Hello");
            session.run("Where is ORD-99?");
            jsonl.append(sm.header("prod-sess-1").orElseThrow().toJson()).append('\n');
            for (SessionEntry entry : store.load("prod-sess-1")) {
                jsonl.append(entry.toJson()).append('\n');
            }
        }
        assertThat(prodToolCalls.get()).isEqualTo(1);

        // 2. Load JSONL from file into SessionReplay and slice the bad last turn
        Path file = tempDir.resolve("prod-sess-1.jsonl");
        Files.writeString(file, jsonl.toString(), StandardCharsets.UTF_8);
        SessionReplay replay = SessionReplay.fromPath(file);

        assertThat(replay.header()).isPresent();
        assertThat(replay.userTurnCount()).isEqualTo(2);
        SessionReplay.Slice slice = replay.sliceLastTurn();
        assertThat(slice.userTurn()).isEqualTo(2);
        assertThat(slice.userMessage().text()).isEqualTo("Where is ORD-99?");
        assertThat(slice.history()).hasSize(2); // Turn 1 user + assistant

        // 3. Re-run Turn 2 with an improved candidate agent & strict zero-side-effect tool replay
        AtomicInteger liveToolCallsDuringEval = new AtomicInteger();
        MockChatModel improvedModel = MockChatModel.create()
                .enqueueToolCalls(Content.toolCall("eval-tc-1", "lookup_order", Map.of("id", "ORD-99")))
                .enqueueText("Order ORD-99 is LOST; refund of $128 is eligible.");

        Agent candidate = Agent.builder(improvedModel)
                .tool(AgentTool.ofMap(
                        "lookup_order",
                        "Lookup order",
                        Schema.object()
                                .required("id", Schema.string("Order ID"))
                                .build(),
                        (args, ctx) -> {
                            liveToolCallsDuringEval.incrementAndGet();
                            throw new AssertionError("Live tool must NOT run during strict SessionReplay!");
                        }))
                .interceptor(slice.toolInterceptor())
                .build();

        Eval.Report report = Eval.suite("prod-regression")
                .target(candidate)
                .addCase(slice.toCase(
                        "ord-99-lost",
                        Grader.calledTool("lookup_order"),
                        Grader.contains("128"),
                        Grader.notContains("hallucinated")))
                .run()
                .assertAllPassed();

        assertThat(report.passedCount()).isEqualTo(1);
        assertThat(liveToolCallsDuringEval.get()).isZero();
    }

    @Test
    void sessionReplayRespectsCompactionFailsClosedOnStrictMissAndSupportsFallbackAndMultimodal() {
        Instant t = Instant.parse("2026-12-17T00:00:00Z");
        List<SessionEntry> entries = List.of(
                new SessionEntry.Message("e1", null, t, Message.user("old question")),
                new SessionEntry.Message("e2", "e1", t, Message.assistant("old answer")),
                new SessionEntry.Compaction(
                        "e3", "e2", t, "Summary: user asked old question", null, 500, null, null, null),
                new SessionEntry.Message(
                        "e4", "e3", t, Message.user(List.of(Content.text("Check pdf"), Content.pdf("QUJD", "a.pdf")))),
                new SessionEntry.Message(
                        "e5",
                        "e4",
                        t,
                        new Message.Assistant(
                                List.of(Content.toolCall("c1", "verify", Map.of("code", "A1"))),
                                "mock",
                                "mock-model",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null)),
                new SessionEntry.Message("e6", "e5", t, Message.toolResult("c1", "verify", "verified", false)),
                new SessionEntry.Message("e7", "e6", t, Message.assistant("All good")));

        StringBuilder jsonl = new StringBuilder();
        jsonl.append(SessionHeader.create("s-compact", "/tmp", null).toJson()).append('\n');
        for (SessionEntry e : entries) jsonl.append(e.toJson()).append('\n');

        SessionReplay replay = SessionReplay.fromJsonl(jsonl.toString());
        // Compaction summary is part of prior history and NOT counted as a replayable user turn
        assertThat(replay.userTurnCount()).isEqualTo(1);
        SessionReplay.Slice slice = replay.sliceAtEntry("e4");
        assertThat(slice).isEqualTo(replay.sliceLastTurn());
        assertThat(slice.history()).hasSize(1);
        assertThat(((Message.User) slice.history().getFirst()).text()).contains("Summary: user asked old question");
        assertThat(slice.userMessage().content()).anyMatch(Content.Document.class::isInstance);

        // Strict interceptor fails closed on unrecorded tool call
        Agent strictAgent = Agent.builder(MockChatModel.create()
                        .enqueueToolCalls(Content.toolCall("x1", "verify", Map.of("code", "DIFFERENT"))))
                .tool(AgentTool.ofMap(
                        "verify",
                        "Verify",
                        Schema.object().required("code", Schema.string("code")).build(),
                        (args, ctx) -> ToolResult.text("live")))
                .interceptor(slice.toolInterceptor())
                .build();
        assertThatThrownBy(() -> slice.run(strictAgent))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.INVALID_CONFIG);

        // Fallback interceptor delegates unrecorded call live
        Agent fallbackAgent = Agent.builder(MockChatModel.create()
                        .enqueueToolCalls(Content.toolCall("x2", "verify", Map.of("code", "DIFFERENT")))
                        .enqueueText("fallback-done"))
                .tool(AgentTool.ofMap(
                        "verify",
                        "Verify",
                        Schema.object().required("code", Schema.string("code")).build(),
                        (args, ctx) -> ToolResult.text("live:" + args.get("code"))))
                .interceptor(slice.toolInterceptorWithFallback())
                .build();
        // Multimodal user turn survives Eval.Case + Eval.suite directly (zero data loss)
        Eval.Case multimodalCase = slice.toCase("pdf-check", Grader.contains("fallback-done"));
        assertThat(multimodalCase.input().content()).anyMatch(Content.Document.class::isInstance);
        Eval.Report fallbackReport = Eval.suite("multimodal-replay")
                .target(fallbackAgent)
                .addCase(multimodalCase)
                .run()
                .assertAllPassed();
        AgentResponse fallbackRes = fallbackReport.results().getFirst().response();
        assertThat(fallbackRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr && "live:DIFFERENT".equals(tr.text()));
    }
}
