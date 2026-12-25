package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Handoff;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiEvalTest {

    record VerdictDto(String label, int score) {}

    record StepDetails(int step, String env) {}

    @Test
    void mockChatModelScriptsThinkingToolsStructuredErrorsAndRecordsRequests() {
        MockChatModel model = MockChatModel.create()
                .enqueueThinking("reasoning...", "hello ")
                .enqueueStructured(new VerdictDto("ok", 95))
                .enqueueError(new JiException(JiException.Code.PROVIDER, "simulated 503"));

        List<String> deltas = new ArrayList<>();
        Message.Assistant first =
                model.chat(Prompt.of("Hi"), io.github.bubbletea007.ji.ai.ChatOptions.defaults(), ev -> {
                    if (ev instanceof io.github.bubbletea007.ji.ai.AssistantEvent.TextDelta(var t)) deltas.add(t);
                    if (ev instanceof io.github.bubbletea007.ji.ai.AssistantEvent.ThinkingDelta(var t)) deltas.add(t);
                });
        assertThat(first.thinking()).isEqualTo("reasoning...");
        assertThat(first.text()).isEqualTo("hello ");
        assertThat(deltas).containsExactly("reasoning...", "hello ");

        VerdictDto structured = model.complete(Prompt.of("Classify"), VerdictDto.class);
        assertThat(structured).isEqualTo(new VerdictDto("ok", 95));

        assertThatThrownBy(() -> model.complete(Prompt.of("Boom")))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("503");
        assertThat(model.callCount()).isEqualTo(3);
    }

    @Test
    void recordingChatModelRecordsAndReplaysConcurrentlyWithoutNetwork(@TempDir Path tempDir) {
        Path cassette = tempDir.resolve("eval-cassette.jsonl");
        AtomicInteger liveCalls = new AtomicInteger();

        MockChatModel live = MockChatModel.create().onRequest((ctx, opts) -> {
            liveCalls.incrementAndGet();
            String last = ((Message.User) ctx.messages().getLast()).text();
            return Message.assistant("echo:" + last);
        });

        // 1) AUTO mode records when cassette does not exist.
        RecordingChatModel recorder = RecordingChatModel.auto(live, cassette);
        assertThat(recorder.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        Eval.suite("record-run")
                .target(Agent.of(recorder))
                .addCase("c1", "alpha", Grader.exactMatch("echo:alpha"))
                .addCase("c2", "beta", Grader.exactMatch("echo:beta"))
                .addCase("c3", "gamma", Grader.exactMatch("echo:gamma"))
                .concurrency(3)
                .run()
                .assertAllPassed();
        assertThat(liveCalls.get()).isEqualTo(3);
        assertThat(cassette).exists();

        // withMatchMode preserves requested AUTO mode (re-evaluates cassette existence cleanly).
        assertThat(recorder.withMatchMode(Vcr.MatchMode.SEQUENTIAL).effectiveMode())
                .isEqualTo(Vcr.Mode.REPLAY);

        // 2) REPLAY mode requires zero delegate / network and handles out-of-order concurrent requests by fingerprint.
        RecordingChatModel replayer = RecordingChatModel.replay(cassette);
        Eval.suite("replay-run")
                .target(Agent.of(replayer))
                .addCase("c3", "gamma", Grader.exactMatch("echo:gamma"))
                .addCase("c1", "alpha", Grader.exactMatch("echo:alpha"))
                .addCase("c2", "beta", Grader.exactMatch("echo:beta"))
                .concurrency(3)
                .run()
                .assertAllPassed();
        assertThat(liveCalls.get()).isEqualTo(3);

        // 3) Unrecorded request fails fast with JiException.
        assertThatThrownBy(() -> replayer.complete(Prompt.of("never-recorded")))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("No recorded entry");

        // 4) Fingerprint distinguishes model, sampling, responseFormat, thinkingLevel, and tool schemas.
        ModelInfo info = ModelInfo.of("test", "m");
        ModelInfo otherModel = ModelInfo.of("test", "m2");
        Prompt ctx = Prompt.of("same");
        String fpDefault = RecordingChatModel.fingerprint(new ChatModel.Request(info, ctx, ChatOptions.defaults()));
        String fpOtherModel =
                RecordingChatModel.fingerprint(new ChatModel.Request(otherModel, ctx, ChatOptions.defaults()));
        String fpTemp = RecordingChatModel.fingerprint(new ChatModel.Request(
                info, ctx, ChatOptions.builder().temperature(0.7).build()));
        String fpStop = RecordingChatModel.fingerprint(new ChatModel.Request(
                info, ctx, ChatOptions.builder().stopSequences(List.of("END")).build()));
        String fpText = RecordingChatModel.fingerprint(new ChatModel.Request(
                info,
                ctx,
                ChatOptions.builder()
                        .responseFormat(ChatOptions.ResponseFormat.TEXT)
                        .build()));
        String fpJson = RecordingChatModel.fingerprint(new ChatModel.Request(
                info,
                ctx,
                ChatOptions.builder()
                        .responseFormat(ChatOptions.ResponseFormat.JSON_OBJECT)
                        .build()));
        String fpHigh = RecordingChatModel.fingerprint(new ChatModel.Request(
                info,
                ctx,
                ChatOptions.builder().thinkingLevel(ThinkingLevel.HIGH).build()));
        assertThat(fpText).isNotEqualTo(fpJson).isNotEqualTo(fpDefault);
        assertThat(fpHigh).isNotEqualTo(fpDefault);
        assertThat(fpOtherModel).isNotEqualTo(fpDefault);
        assertThat(fpTemp).isNotEqualTo(fpDefault);
        assertThat(fpStop).isNotEqualTo(fpDefault);
    }

    @Test
    void evalSuiteRunsConcurrentTrajectoryLlmJudgeAndEnforcesPassRateGate() {
        AgentTool<Map<String, Object>> lookup = AgentTool.ofMap(
                "lookup_order",
                "Lookup order",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("Order " + args.get("id") + ": duplicate charge"));
        AgentTool<Map<String, Object>> refund = AgentTool.ofMap(
                "refund",
                "Issue refund",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("Refunded " + args.get("id")));

        MockChatModel judge = MockChatModel.create()
                .onRequest((ctx, opts) -> Message.assistant("{\"score\":0.92,\"reason\":\"Clear and accurate\"}"));

        Eval.Report report = Eval.suite("support-agent")
                .task(evalCase -> {
                    if ("refund".equals(evalCase.name())) {
                        MockChatModel triageModel = MockChatModel.create()
                                .enqueueToolCall("h1", "transfer_to_billing", Map.of("reason", "refund"));
                        MockChatModel billingModel = MockChatModel.create()
                                .enqueueToolCall("t1", "lookup_order", Map.of("id", "42"))
                                .enqueueToolCall("t2", "refund", Map.of("id", "42"))
                                .enqueueText("Order #42 has been refunded.");
                        Agent billing = Agent.builder(billingModel)
                                .tools(lookup, refund)
                                .build();
                        Agent triage = Agent.builder(triageModel)
                                .tool(Handoff.to("transfer_to_billing", "Transfer to billing", billing))
                                .build();
                        return triage.run(List.of(evalCase.input()));
                    }
                    MockChatModel faqModel = MockChatModel.create().enqueueText("You can return items within 7 days.");
                    return Agent.of(faqModel).run(List.of(evalCase.input()));
                })
                .grader(Grader.noToolErrors())
                .grader(Grader.withinTurns(5))
                .grader(Grader.withinTokens(1_000))
                .grader(Grader.withinDuration(Duration.ofSeconds(5)))
                .grader(Grader.llmJudge(judge, "Response is concise and directly answers the customer"))
                .addCase(
                        "refund",
                        "Order #42 was charged twice",
                        "Refund confirmed for order #42",
                        Grader.calledToolsInOrder("transfer_to_billing", "lookup_order", "refund"),
                        Grader.toolArgumentsMatch("refund", args -> "42".equals(args.get("id"))),
                        Grader.contains("refunded"))
                .addCase("faq", "What is the return window?", Grader.contains("7 days"), Grader.notCalledTool("refund"))
                .concurrency(2)
                .run()
                .assertAllPassed();

        assertThat(report.total()).isEqualTo(2);
        assertThat(report.passRate()).isEqualTo(1.0);
        assertThat(report.averageScore()).isGreaterThan(0.9);
        assertThat(report.summary()).contains("support-agent").contains("[PASS]");

        // Verify empty suite reports 0.0 passRate & averageScore and fails assertAllPassed().
        Eval.Report empty = Eval.suite("empty-suite")
                .target(Agent.of(MockChatModel.create()))
                .run();
        assertThat(empty.passRate()).isZero();
        assertThat(empty.averageScore()).isZero();
        assertThatThrownBy(empty::assertAllPassed).isInstanceOf(AssertionError.class);

        // Verify assertPassRate fails with readable summary when below threshold.
        Eval.Report failing = Eval.suite("gate-check")
                .target(Agent.of(MockChatModel.create().enqueueText("wrong")))
                .addCase("fail-case", "Say ok", Grader.contains("ok"))
                .run();
        assertThatThrownBy(() -> failing.assertPassRate(0.9))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("gate-check")
                .hasMessageContaining("[FAIL]")
                .hasMessageContaining("Expected output to contain \"ok\"");
    }

    @Test
    void recordingToolsRecordsExternalIoAndReplaysAgainstNewPromptWithoutCallingLiveTool(@TempDir Path tempDir) {
        Path cassette = tempDir.resolve("tools-cassette.jsonl");
        AtomicInteger externalApiCalls = new AtomicInteger();
        AtomicInteger localHelperCalls = new AtomicInteger();

        AgentTool<Map<String, Object>> externalApi = AgentTool.ofMap(
                "fetch_order",
                "External order API",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> {
                    externalApiCalls.incrementAndGet();
                    return ToolResult.text("Order#" + args.get("id") + ":PAID");
                });
        AgentTool<Map<String, Object>> localHelper = AgentTool.ofMap(
                "local_format",
                "Pure local helper",
                Schema.object().required("v", Schema.string()).build(),
                (args, ctx) -> {
                    localHelperCalls.incrementAndGet();
                    return ToolResult.text("[" + args.get("v") + "]");
                });

        // 1) AUTO mode records live external tool executions (excluding local_format).
        RecordingTools recorder = RecordingTools.auto(cassette).withExcludedTools("local_format");
        assertThat(recorder.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        Agent v1 = Agent.builder(MockChatModel.create()
                        .enqueueToolCall("t1", "fetch_order", Map.of("id", "99"))
                        .enqueueToolCall("t2", "local_format", Map.of("v", "PAID"))
                        .enqueueText("v1-ok"))
                .systemPrompt("Prompt V1")
                .tools(externalApi, localHelper)
                .interceptor(recorder)
                .build();
        assertThat(v1.run("check 99").text()).isEqualTo("v1-ok");
        assertThat(externalApiCalls.get()).isEqualTo(1);
        assertThat(localHelperCalls.get()).isEqualTo(1);

        // 2) REPLAY mode replays frozen external tool snapshot against a BRAND NEW Prompt V2 & model.
        RecordingTools replayer = RecordingTools.auto(cassette).withExcludedTools("local_format");
        assertThat(replayer.effectiveMode()).isEqualTo(Vcr.Mode.REPLAY);
        Agent v2 = Agent.builder(MockChatModel.create()
                        .enqueueToolCall("t1", "fetch_order", Map.of("id", "99"))
                        .enqueueToolCall("t2", "local_format", Map.of("v", "PAID"))
                        .enqueueText("v2-improved"))
                .systemPrompt("Prompt V2 (completely rewritten)")
                .tools(externalApi, localHelper)
                .interceptor(replayer)
                .build();
        var resV2 = v2.run("check 99");
        assertThat(resV2.text()).isEqualTo("v2-improved");
        assertThat(resV2.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr && tr.text().equals("Order#99:PAID"));
        assertThat(externalApiCalls.get()).isEqualTo(1); // External API was NEVER called again!
        assertThat(localHelperCalls.get()).isEqualTo(2); // Excluded local helper still ran live!
    }

    @Test
    void withTransformsPreserveExplicitRecordModeAndAppendWithoutTruncating(@TempDir Path tempDir) throws Exception {
        // 1. RecordingTools in explicit RECORD mode appends without truncating on withExcludedTools.
        Path toolsCassette = tempDir.resolve("keep-tools.jsonl");
        AgentTool<Map<String, Object>> alpha = AgentTool.ofMap(
                "alpha",
                "Alpha",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("A:" + args.get("id")));
        AgentTool<Map<String, Object>> beta = AgentTool.ofMap(
                "beta",
                "Beta",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("B:" + args.get("id")));
        AgentTool<Map<String, Object>> skipped = AgentTool.ofMap(
                "skipped",
                "Skipped",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("S:" + args.get("id")));

        RecordingTools first = RecordingTools.record(toolsCassette);
        assertThat(first.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        Agent.builder(MockChatModel.create()
                        .enqueueToolCall("t1", "alpha", Map.of("id", "1"))
                        .enqueueText("ok-1"))
                .tools(alpha, beta, skipped)
                .interceptor(first)
                .build()
                .run("run-1");

        RecordingTools derived = first.withExcludedTools("skipped");
        assertThat(derived.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        Agent.builder(MockChatModel.create()
                        .enqueueToolCall("t2", "beta", Map.of("id", "2"))
                        .enqueueToolCall("t3", "skipped", Map.of("id", "3"))
                        .enqueueText("ok-2"))
                .tools(alpha, beta, skipped)
                .interceptor(derived)
                .build()
                .run("run-2");

        List<String> toolLines = java.nio.file.Files.readAllLines(toolsCassette);
        assertThat(toolLines).hasSize(2);
        assertThat(toolLines.get(0)).contains("\"alpha\"");
        assertThat(toolLines.get(1)).contains("\"beta\"");

        // 2. RecordingChatModel in explicit RECORD mode appends without truncating on withMatchMode.
        Path modelCassette = tempDir.resolve("keep-model.jsonl");
        MockChatModel live = MockChatModel.create().enqueueText("r1").enqueueText("r2");
        RecordingChatModel rec1 = RecordingChatModel.record(live, modelCassette);
        assertThat(rec1.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        assertThat(rec1.complete("p1").text()).isEqualTo("r1");

        RecordingChatModel rec2 = rec1.withMatchMode(Vcr.MatchMode.SEQUENTIAL);
        assertThat(rec2.effectiveMode()).isEqualTo(Vcr.Mode.RECORD);
        assertThat(rec2.complete("p2").text()).isEqualTo("r2");

        List<String> modelLines = java.nio.file.Files.readAllLines(modelCassette);
        assertThat(modelLines).hasSize(2);
        assertThat(modelLines.get(0)).contains("\"r1\"");
        assertThat(modelLines.get(1)).contains("\"r2\"");
    }

    @Test
    void vcrFacadeRecordsAndReplaysModelsAndTools(@TempDir Path tempDir) {
        Path modelCassette = tempDir.resolve("facade-model.jsonl");
        Path toolCassette = tempDir.resolve("facade-tools.jsonl");
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();

        AgentTool<Map<String, Object>> lookup = AgentTool.ofMap(
                "lookup",
                "Lookup",
                Schema.object().required("key", Schema.string()).build(),
                (args, ctx) -> {
                    toolCalls.incrementAndGet();
                    return ToolResult.text("val:" + args.get("key"));
                });
        MockChatModel live = MockChatModel.create().onRequest((ctx, opts) -> {
            modelCalls.incrementAndGet();
            boolean hasToolResult = ctx.messages().stream().anyMatch(Message.ToolResult.class::isInstance);
            return hasToolResult
                    ? Message.assistant("final-ok")
                    : new Message.Assistant(
                            List.of(Content.toolCall("c1", "lookup", Map.of("key", "k1"))),
                            "mock",
                            "mock-1",
                            Usage.ZERO,
                            StopReason.TOOL_USE,
                            null);
        });

        Agent recorder = Agent.builder(Vcr.model(live, modelCassette))
                .tool(lookup)
                .interceptor(Vcr.tools(toolCassette))
                .build();
        assertThat(recorder.run("fetch").text()).isEqualTo("final-ok");
        assertThat(modelCalls).hasValue(2);
        assertThat(toolCalls).hasValue(1);

        Agent replayer = Agent.builder(Vcr.replayModel(modelCassette))
                .tool(lookup)
                .interceptor(Vcr.tools(toolCassette, Vcr.Mode.REPLAY))
                .build();
        assertThat(replayer.run("fetch").text()).isEqualTo("final-ok");
        assertThat(modelCalls).hasValue(2);
        assertThat(toolCalls).hasValue(1);
    }

    @Test
    void recordingToolsPreservesSuspendAndDetailsAndSkipsOccurrenceOnException(@TempDir Path tempDir) {
        Path toolCassette = tempDir.resolve("suspend-tools.jsonl");
        AtomicInteger attempts = new AtomicInteger();

        AgentTool<Map<String, Object>> gate = AgentTool.ofMap(
                "approve_deploy",
                "Requires durable approval",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new JiException(JiException.Code.INVALID_CONFIG, "transient config glitch");
                    }
                    return ToolResult.suspended("waiting approval", Map.of("ticket", "T-42"))
                            .withDetails(Map.of("step", 2, "env", "prod"));
                });

        // 1) First call fails with non-swallowed INVALID_CONFIG (must NOT advance occurrence),
        //    second call succeeds with Suspend + details and records at occurrence 0.
        RecordingTools recorder = RecordingTools.record(toolCassette);
        Agent recAgent = Agent.builder(MockChatModel.create()
                        .enqueueToolCall("tc-1", "approve_deploy", Map.of("id", "1"))
                        .enqueueToolCall("tc-2", "approve_deploy", Map.of("id", "1")))
                .tool(gate)
                .interceptor(recorder)
                .build();
        try (SessionManager recSessions =
                SessionManager.builder(recAgent, SessionStore.inMemory()).build()) {
            assertThatThrownBy(() -> recSessions.open("s-err").run("deploy 1"))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
            AgentResponse suspended = recSessions.open("s-ok").run("deploy 1");
            assertThat(suspended.isSuspended()).isTrue();
        }
        assertThat(attempts).hasValue(2);

        // 2) Replay matches occurrence 0 cleanly and preserves Suspend effect + metadata + details.
        RecordingTools replayer = RecordingTools.replay(toolCassette);
        AtomicInteger replayHits = new AtomicInteger();
        AgentTool<Map<String, Object>> neverCalled = AgentTool.ofMap(
                "approve_deploy",
                "Requires durable approval",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> {
                    replayHits.incrementAndGet();
                    return ToolResult.text("should not run");
                });
        var captured = new ArrayList<ToolResult>();
        Agent replayAgent = Agent.builder(
                        MockChatModel.create().enqueueToolCall("tc-3", "approve_deploy", Map.of("id", "1")))
                .tool(neverCalled)
                .interceptor(new AgentInterceptor() {
                    @Override
                    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
                        ToolResult res = next.proceed(call);
                        captured.add(res);
                        return res;
                    }
                })
                .interceptor(replayer)
                .build();
        try (SessionManager replaySessions =
                SessionManager.builder(replayAgent, SessionStore.inMemory()).build()) {
            AgentResponse replayed = replaySessions.open("s-replay").run("deploy 1");
            assertThat(replayed.isSuspended()).isTrue();
        }
        assertThat(replayHits).hasValue(0);
        assertThat(captured).singleElement().satisfies(tr -> {
            assertThat(tr.text()).isEqualTo("waiting approval");
            assertThat(tr.effect())
                    .isInstanceOfSatisfying(
                            ToolResult.Effect.Suspend.class,
                            s -> assertThat(s.metadata()).containsEntry("ticket", "T-42"));
            assertThat(tr.detailsAs(StepDetails.class)).contains(new StepDetails(2, "prod"));
        });

        // 3) MockChatModel.reset() clears fallbackHandler as well as queued responses & requests.
        MockChatModel resettable = MockChatModel.create().onRequest((ctx, opts) -> Message.assistant("fallback"));
        assertThat(resettable.complete(Prompt.of("hi")).text()).isEqualTo("fallback");
        resettable.reset();
        assertThat(resettable.callCount()).isZero();
        assertThatThrownBy(() -> resettable.complete(Prompt.of("hi"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void evalMetadataMergeJsonReportCompositeGradersJudgePromptAndCancellation() {
        // 1) Case.withMetadata merges incrementally rather than overwriting.
        Eval.Case evalCase = Eval.Case.of("c1", "What is 2+2?", "4")
                .withMetadata(Map.of("domain", "math"))
                .withMetadata(Map.of("tier", "smoke"));
        assertThat(evalCase.metadata()).containsEntry("domain", "math").containsEntry("tier", "smoke");

        // 2) Judge receives temperature=0.0 and XML-delimited output & tool outputs.
        List<ChatOptions> judgeOpts = new ArrayList<>();
        List<String> judgePrompts = new ArrayList<>();
        MockChatModel judge = MockChatModel.create().onRequest((prompt, opts) -> {
            judgeOpts.add(opts);
            judgePrompts.add(((Message.User) prompt.messages().getLast()).text());
            return Message.assistant("{\"score\":0.95,\"reason\":\"Exact\"}");
        });

        AgentTool<Map<String, Object>> calc = AgentTool.ofMap(
                "calc", "Calculator", Schema.emptyObject(), (args, ctx) -> ToolResult.text("computed=4"));
        Agent agent = Agent.builder(MockChatModel.create()
                        .enqueueToolCall("t1", "calc", Map.of())
                        .enqueueText("4"))
                .tool(calc)
                .build();

        Eval.Report report = Eval.suite("json-and-graders")
                .target(agent)
                .grader(Grader.allOf(Grader.exactMatchExpected(), Grader.containsExpected()))
                .grader(Grader.anyOf(Grader.contains("nope"), Grader.contains("4")))
                .grader(Grader.llmJudge(judge, "Must match expected answer"))
                .addCase(evalCase)
                .run()
                .assertAllPassed();

        assertThat(judgeOpts)
                .singleElement()
                .extracting(ChatOptions::temperature)
                .isEqualTo(0.0);
        assertThat(judgePrompts).singleElement().asString().contains("<agent_output>", "<tool_outputs>", "computed=4");

        // 3) Report.toJson() emits structured valid JSON.
        @SuppressWarnings("unchecked")
        Map<String, Object> json = JsonCodec.read(report.toJson(), Map.class);
        assertThat(json)
                .containsEntry("suiteName", "json-and-graders")
                .containsEntry("total", 1)
                .containsEntry("passed", 1);

        // 4) Pre-cancelled suite aborts with JiException(ABORTED).
        CancellationToken cancelled = new CancellationToken();
        cancelled.cancel();
        assertThatThrownBy(() -> Eval.suite("cancelled-suite")
                        .target(Agent.of(MockChatModel.create().enqueueText("ok")))
                        .addCase("c", "hi")
                        .cancellation(cancelled)
                        .run())
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
    }
}
