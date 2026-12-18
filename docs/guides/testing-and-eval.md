# Testing, VCR Replay & CI Evaluation (`ji-eval`)

**English** | [简体中文](testing-and-eval.zh-CN.md) | [Docs Home](../README.md)

`ji-eval` depends **only** on `ji-agent-core` (zero JUnit, Mockito, or HTTP mock server dependencies), giving you three complementary testing tiers:
1. **`MockChatModel`** — millisecond unit tests for tool wiring, guardrails, and structured outputs
2. **`Vcr` (`RecordingChatModel` + `RecordingTools`)** — record live LLM & tool traffic once into JSONL cassettes, replay deterministically in CI at zero token cost
3. **`SessionReplay` + `Eval` + `Grader`** — turn any exported production JSONL incident into a 5-line regression benchmark

---

## 1. Unit Testing Tool & Interceptor Logic (`MockChatModel`)

```java
import java.util.Map;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.eval.MockChatModel;

MockChatModel mock = MockChatModel.create()
        .enqueueToolCall("c1", "lookupOrder", Map.of("orderId", "ORD-42"))
        .enqueueText("Order ORD-42 is eligible for refund.");

Agent agent = Agent.builder(mock).toolsFrom(new OrderTools()).build();
AgentResponse res = agent.run("Check ORD-42");

assert mock.callCount() == 2;
assert res.text().contains("eligible for refund");
```

`MockChatModel` is thread-safe and also supports `.enqueueThinking(...)`, `.enqueueStructured(...)`, `.enqueueError(...)`, `.onRequest(req -> ...)`, `.requests()`, and `.lastRequest()`.

---

## 2. Freezing HTTP & Tool I/O with VCR Cassettes (`Vcr`)

In `Vcr.Mode.AUTO`, the first local run hits your real LLM and real external tools and writes JSONL cassettes under `src/test/resources/cassettes/`. Subsequent runs (and offline CI builds) replay instantaneously by canonical request SHA-256 fingerprint (`MatchMode.BY_REQUEST`, safe for parallel runs):

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.eval.RecordingTools;
import io.github.bubbletea007.ji.eval.Vcr;

ChatModel vcrModel = Vcr.model(liveModel, Path.of("src/test/resources/cassettes/refund-model.jsonl"));
RecordingTools vcrTools = Vcr.tools(Path.of("src/test/resources/cassettes/refund-tools.jsonl"));

Agent testAgent = Agent.builder(vcrModel)
        .toolsFrom(orderTools)
        .interceptor(vcrTools) // Or replay strictly in CI without liveModel via Vcr.replayModel(path)
        .build();
```

> **Tip**: Freeze *only* external tools with `RecordingTools.replay(path)` while swapping `liveModel` for a new candidate LLM or new system prompt to benchmark prompt upgrades without triggering real downstream API side-effects!

---

## 3. Turning Production JSONL Incidents into CI Gates (`SessionReplay` + `Eval`)

When a production conversation misbehaves on turn 8, export its JSONL session file and turn that exact turn into a deterministic CI evaluation case in 5 lines — automatically projecting any `Compaction` summaries and replaying historical tool results with zero production side-effects:

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.eval.Eval;
import io.github.bubbletea007.ji.eval.Grader;
import io.github.bubbletea007.ji.eval.SessionReplay;

// 1. Load production session journal and slice at the problematic last user turn:
SessionReplay replay = SessionReplay.fromPath(Path.of("src/test/resources/incidents/prod-case-42.jsonl"));
SessionReplay.Slice slice = replay.sliceLastTurn(); // Also supports sliceAtTurn(n) or sliceAtEntry(id)

// 2. Test your improved prompt against the exact historical context + frozen tool outputs:
Agent candidate = productionAgent.toBuilder()
        .systemPrompt(improvedSystemPrompt)
        .interceptor(slice.toolInterceptor()) // Fail-closed replay (or toolInterceptorWithFallback())
        .build();

// 3. Run concurrent Virtual-Thread evaluation suite with deterministic & LLM-as-a-Judge graders:
Eval.Report report = Eval.suite("support-regression")
        .target(candidate)
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "Answer is accurate, polite, and cites the order ID"))
        .addCase(slice.toCase(
                "prod-case-42",
                Grader.calledTool("lookupOrder"),
                Grader.notContains("hallucinated policy")))
        .addCase("return-window-faq", "What is your return window?", Grader.contains("7 days"))
        .concurrency(4)
        .run();

System.out.println(report.summary());
report.assertPassRate(0.95); // Throws AssertionError in CI if pass rate drops below 95%
```

---

**← Previous:** [Workspace, MCP & IDE ACP Server](workspace-mcp-acp.md) · **Next →** [Production Readiness Checklist](production-checklist.md)
