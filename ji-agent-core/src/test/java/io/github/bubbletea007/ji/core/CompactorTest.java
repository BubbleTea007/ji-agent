package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.middleware.Compactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompactorTest {

    @Test
    void compactionRecordsSummarizerProviderAndModel() {
        FauxChatModel summarizer = new FauxChatModel(ModelInfo.of("test", "summarizer")).enqueueText("summary");
        Compactor compactor = Compactor.of(summarizer, 1, 1);

        Optional<Compaction> compaction =
                compactor.summarize(List.of(Message.user("one"), Message.user("two"), Message.user("three")), null);

        assertThat(compaction).isPresent();
        assertThat(compaction.get().details()).containsEntry("provider", "test").containsEntry("modelId", "summarizer");
    }

    @Test
    void overflowDetectionGuardsAgainstPrefixedCodesButCatchesBodyLimits() {
        assertThat(Compactor.isContextOverflow(new JiException(JiException.Code.PROVIDER, "plugin_request_too_large")))
                .isFalse();
        assertThat(Compactor.isContextOverflow(
                        new JiException(JiException.Code.PROVIDER, "decoded body exceeds 50331648 bytes")))
                .isTrue();
    }

    @Test
    void cjkAwareTokenEstimationIsConservative() {
        assertThat(Compactor.estimateTextTokens("你好世界测试文本")).isGreaterThan(Compactor.estimateTextTokens("abcdefgh"));
    }

    @Test
    void realUsageAnchorCalibratesThresholdWithoutCompactingHugeSystemPrompt() {
        FauxChatModel summarizer = new FauxChatModel().enqueueText("Compacted PDF turn.");
        Compactor compactor = Compactor.of(summarizer, 10_000, 5_000).withContextWindow(100_000);

        Message.Assistant heavyReply = new Message.Assistant(
                List.of(Content.text("ok")),
                "test",
                "m",
                new Usage(88_000, 2_000, 0, 0, 0, 90_000),
                StopReason.STOP,
                null);
        Prompt pdfPrompt = Prompt.of(
                "sys",
                List.of(
                        Message.user(List.of(Content.text("analyze"), Content.pdf("https://example.com/a.pdf"))),
                        heavyReply,
                        Message.user("next")));
        assertThat(compactor.estimateTokens(pdfPrompt)).isGreaterThanOrEqualTo(90_000);
        assertThat(compactor.shouldCompact(pdfPrompt, 100_000)).isTrue();

        // Huge system prompt + tiny messages should NOT compact even when total usage is high
        String hugeSys = "s".repeat(360_000);
        Prompt hugeSysPrompt = Prompt.of(hugeSys, List.of(Message.user("hi"), heavyReply, Message.user("again")));
        assertThat(compactor.shouldCompact(hugeSysPrompt, 100_000)).isFalse();
    }

    @Test
    void stalePreCompactionAnchorDoesNotLoopAfterFailedRetry() {
        FauxChatModel summarizer =
                new FauxChatModel().enqueueText("Summary once.").enqueueText("Should never be called twice.");
        int[] modelCalls = {0};
        FauxChatModel main = new FauxChatModel().onRequest((p, o) -> {
            if (modelCalls[0]++ == 0) throw new JiException(JiException.Code.PROVIDER, "transient error");
            return new FauxChatModel().assistantText("recovered");
        });
        Compactor compactor = Compactor.of(summarizer, 10, 14).withContextWindow(100);
        Agent agent = Agent.builder(main).interceptor(compactor).build();

        Message.Assistant heavy = new Message.Assistant(
                List.of(Content.text("prior answer")),
                "faux",
                "faux-model",
                new Usage(500, 20, 0, 0, 0, 520),
                StopReason.STOP,
                null);
        try (AgentSession session = agent.newSession("stale-anchor", List.of(Message.user("first"), heavy))) {
            assertThatThrownBy(() -> session.run("trigger"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("transient error");
            assertThat(summarizer.requests()).hasSize(1);
            assertThat(session.messages()).contains(heavy);

            assertThat(session.run("retry").text()).isEqualTo("recovered");
            assertThat(summarizer.requests()).hasSize(1);
        }

        // Stateless cross-restart guard: summary prefix + no media + anchor > 3x heuristic is ignored
        Message.Assistant postReloadHeavy = new Message.Assistant(
                List.of(Content.text("prior answer")),
                "faux",
                "faux-model",
                new Usage(500, 20, 0, 0, 0, 520),
                StopReason.STOP,
                null);
        Compactor fresh = Compactor.of(new FauxChatModel(), 10, 50).withContextWindow(100);
        Prompt reloaded =
                Prompt.of("sys", List.of(Compaction.summaryMessage("compact"), postReloadHeavy, Message.user("hi")));
        assertThat(fresh.shouldCompact(reloaded, 100)).isFalse();
    }

    @Test
    void stage1ToolResultPruningSkipsSummarizerAndStaysEphemeralAcrossTurns() {
        FauxChatModel summarizer = new FauxChatModel().enqueueText("Should not summarize.");
        FauxChatModel main = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(Content.text("turn1-ok")),
                        "faux",
                        "faux-model",
                        new Usage(120, 10, 0, 0, 0, 130),
                        StopReason.STOP,
                        null))
                .enqueue(new Message.Assistant(
                        List.of(Content.text("turn2-ok")),
                        "faux",
                        "faux-model",
                        new Usage(130, 10, 0, 0, 0, 140),
                        StopReason.STOP,
                        null));
        // Reserve 100 on window 600 -> threshold 500; old tool result ~750 tokens, pruned ~20 tokens
        Compactor compactor =
                Compactor.of(summarizer, 100, 20).withContextWindow(600).withToolResultPruning(100);
        Agent agent = Agent.builder(main).interceptor(compactor).build();

        String hugeOutput = "x".repeat(3_000);
        List<Message> initial = List.of(
                Message.user("inspect logs"),
                new Message.Assistant(
                        List.of(Content.toolCall("tc1", "read_logs", Map.of())),
                        "faux",
                        "faux-model",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null),
                Message.toolResult("tc1", "read_logs", hugeOutput, false),
                Message.user("recent question"),
                Message.assistant("noted"));
        try (AgentSession session = agent.newSession("micro-1", initial)) {
            assertThat(session.run("q1").text()).isEqualTo("turn1-ok");
            assertThat(session.run("q2").text()).isEqualTo("turn2-ok");
            assertThat(summarizer.requests()).isEmpty();

            // Both model turns received pruned output, while persisted session history stays intact
            for (var req : main.requests()) {
                Message.ToolResult tr = req.prompt().messages().stream()
                        .filter(Message.ToolResult.class::isInstance)
                        .map(Message.ToolResult.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertThat(tr.text()).startsWith("[Pruned read_logs tool output (3000 chars)]");
            }
            Message.ToolResult persisted = session.messages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(persisted.text()).isEqualTo(hugeOutput);
        }
    }

    @Test
    void pruningEscalatesToSummarizerWhenInsufficientAndHonorsDisableAndOverflowFallback() {
        // 1. Escalates when pruning alone cannot bring context below threshold
        FauxChatModel escSummarizer = new FauxChatModel().enqueueText("Escalated summary.");
        FauxChatModel escMain = new FauxChatModel().enqueueText("ok");
        Compactor tight =
                Compactor.of(escSummarizer, 10, 20).withContextWindow(200).withToolResultPruning(100);
        try (AgentSession session = Agent.builder(escMain)
                .interceptor(tight)
                .build()
                .newSession(
                        "esc-1",
                        List.of(
                                Message.user("a".repeat(800)),
                                new Message.Assistant(
                                        List.of(Content.toolCall("tc1", "t", Map.of())),
                                        "faux",
                                        "m",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                Message.toolResult("tc1", "t", "x".repeat(500), false),
                                Message.user("tail"),
                                Message.assistant("noted")))) {
            assertThat(session.run("go").text()).isEqualTo("ok");
            assertThat(escSummarizer.requests()).hasSize(1);
        }

        // 2. withToolResultPruning(0) disables Stage 1 and calls Stage 2 directly
        FauxChatModel disSummarizer = new FauxChatModel().enqueueText("Direct summary.");
        FauxChatModel disMain = new FauxChatModel().enqueueText("ok");
        Compactor disabled =
                Compactor.of(disSummarizer, 100, 20).withContextWindow(600).withToolResultPruning(0);
        try (AgentSession session = Agent.builder(disMain)
                .interceptor(disabled)
                .build()
                .newSession(
                        "dis-1",
                        List.of(
                                Message.user("start"),
                                new Message.Assistant(
                                        List.of(Content.toolCall("tc1", "read_logs", Map.of())),
                                        "faux",
                                        "m",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                Message.toolResult("tc1", "read_logs", "x".repeat(3_000), false),
                                Message.user("tail"),
                                Message.assistant("noted")))) {
            assertThat(session.run("go").text()).isEqualTo("ok");
            assertThat(disSummarizer.requests()).hasSize(1);
        }

        // 3. Overflow after Stage 1 pruned turn falls back to Stage 2 compaction and retries
        FauxChatModel ovSummarizer = new FauxChatModel().enqueueText("Overflow summary.");
        int[] attempts = {0};
        FauxChatModel ovMain = new FauxChatModel().onRequest((p, o) -> {
            if (attempts[0]++ == 0) throw new JiException(JiException.Code.PROVIDER, "input is too long");
            return new FauxChatModel().assistantText("recovered-after-prune-overflow");
        });
        Compactor ovCompactor =
                Compactor.of(ovSummarizer, 100, 20).withContextWindow(600).withToolResultPruning(100);
        try (AgentSession session = Agent.builder(ovMain)
                .interceptor(ovCompactor)
                .build()
                .newSession(
                        "ov-prune-1",
                        List.of(
                                Message.user("start"),
                                new Message.Assistant(
                                        List.of(Content.toolCall("tc1", "read_logs", Map.of())),
                                        "faux",
                                        "m",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                Message.toolResult("tc1", "read_logs", "x".repeat(3_000), false),
                                Message.user("tail"),
                                Message.assistant("noted")))) {
            assertThat(session.run("go").text()).isEqualTo("recovered-after-prune-overflow");
            assertThat(ovSummarizer.requests()).hasSize(1);
            assertThat(attempts[0]).isEqualTo(2);
        }
    }

    @Test
    void thresholdCompactionSkipsLoneUserPrefixOnFreshToolSpikeThenPrunesOnNextTurn() {
        FauxChatModel summarizer = new FauxChatModel().enqueueText("Should never summarize lone user prompt.");
        String hugeOutput = "x".repeat(4_000);
        AgentTool<Map<String, Object>> dump = AgentTool.ofMap(
                "dump",
                "Dump large output",
                io.github.bubbletea007.ji.ai.Schema.object().build(),
                true,
                (args, ctx) -> ToolResult.text(hugeOutput));
        FauxChatModel main = new FauxChatModel()
                .enqueueToolCall("tc1", "dump", Map.of())
                .enqueue(new Message.Assistant(
                        List.of(Content.text("summary-of-dump")),
                        "faux",
                        "faux-model",
                        new Usage(1_200, 20, 0, 0, 0, 1_220),
                        StopReason.STOP,
                        null))
                .enqueueText("follow-up-ok");
        // Threshold = 1200 - 300 = 900; fresh 4000-char ToolResult (~1000 tokens) spikes turn 1 call 2
        Compactor compactor =
                Compactor.of(summarizer, 300, 80).withContextWindow(1_200).withToolResultPruning(400);
        Agent agent = Agent.builder(main).tool(dump).interceptor(compactor).build();

        try (AgentSession session = agent.newSession("fresh-spike-1")) {
            assertThat(session.run("call dump").text()).isEqualTo("summary-of-dump");
            assertThat(summarizer.requests()).isEmpty();

            assertThat(session.run("next question").text()).isEqualTo("follow-up-ok");
            assertThat(summarizer.requests()).isEmpty();

            Message.ToolResult sentOnTurn2 = main.requests().get(2).prompt().messages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(sentOnTurn2.text()).startsWith("[Pruned dump tool output (4000 chars)]");

            Message.ToolResult persisted = session.messages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(persisted.text()).isEqualTo(hugeOutput);
        }
    }
}
