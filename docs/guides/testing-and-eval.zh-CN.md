# 单元测试、VCR 录制回放与 CI 评估门禁 (`ji-eval`)

[English](testing-and-eval.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

`ji-eval` 除 `ji-agent-core` 外**零任何三方依赖**（不强绑特定版本的 JUnit 或 Mockito），为你提供从“毫秒级单测”到“线上坏例一键转 CI 门禁”的三层测试武器库：
1. **`MockChatModel`** —— 零网络开销验证工具参数绑定、拦截器护栏与结构化解析；
2. **`Vcr`（`RecordingChatModel` + `RecordingTools`）** —— 本地首次录制真实大模型与外部工具交互为 JSONL 磁带，CI 离线零 Token 成本并发确定性回放；
3. **`SessionReplay` + `Eval` + `Grader`** —— 5 行代码把线上导出的翻车会话切片成回归评测套件。

---

## 1. 毫秒级离线单元测试（`MockChatModel`）

```java
import java.util.Map;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.eval.MockChatModel;

MockChatModel mock = MockChatModel.create()
        .enqueueToolCall("c1", "lookupOrder", Map.of("orderId", "ORD-42"))
        .enqueueText("订单 ORD-42 符合重复扣款退款条件。");

Agent agent = Agent.builder(mock).toolsFrom(new OrderTools()).build();
AgentResponse res = agent.run("查一下 ORD-42");

assert mock.callCount() == 2;
assert res.text().contains("符合重复扣款退款条件");
```

`MockChatModel` 线程安全，同时支持编排思考块 `.enqueueThinking(...)`、结构化对象 `.enqueueStructured(...)`、模拟异常 `.enqueueError(...)`、动态回调 `.onRequest(req -> ...)` 以及断言请求历史 `.requests()`。

---

## 2. VCR 磁带录制与离线回放（`Vcr`）

默认 `Vcr.Mode.AUTO` 下：当磁带文件不存在时自动请求真实模型/工具并录制保存；磁带存在时直接按规范化请求 SHA-256 指纹（天然支持多线程并发测试）毫秒级离线回放：

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.eval.RecordingTools;
import io.github.bubbletea007.ji.eval.Vcr;

ChatModel vcrModel = Vcr.model(liveModel, Path.of("src/test/resources/cassettes/refund-model.jsonl"));
RecordingTools vcrTools = Vcr.tools(Path.of("src/test/resources/cassettes/refund-tools.jsonl"));

Agent testAgent = Agent.builder(vcrModel)
        .toolsFrom(orderTools)
        .interceptor(vcrTools) // CI 纯离线环境无需 liveModel，直接用 Vcr.replayModel(path)
        .build();
```

> **提示词调优神器**：只用 `RecordingTools.replay(path)` 冻结外部业务工具返回值，同时把模型换成你新升级的候选大模型或新 Prompt，就能在**零线上业务写库副作用**下对比新旧 Prompt 效果！

---

## 3. 把线上故障会话 5 行变成 CI 回归门禁（`SessionReplay` + `Eval`）

当线上某个多轮会话在第 8 轮回答幻觉或漏调工具时，只需导出该会话的 JSONL 日志，`SessionReplay` 会自动还原历史压缩快照（`Compaction`）并精准切出问题轮次，结合虚拟线程并发 `Eval` 套件与组合评分器 `Grader` 建立回归防线：

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.eval.Eval;
import io.github.bubbletea007.ji.eval.Grader;
import io.github.bubbletea007.ji.eval.SessionReplay;

// 1. 加载线上导出的会话日志，精准切片到最后一轮用户提问（也支持 sliceAtTurn(n) / sliceAtEntry(id)）：
SessionReplay replay = SessionReplay.fromPath(Path.of("src/test/resources/incidents/prod-case-42.jsonl"));
SessionReplay.Slice slice = replay.sliceLastTurn();

// 2. 基于原生产 Agent 派生新 Prompt 候选版本，并挂载零副作用历史工具回放拦截器：
Agent candidate = productionAgent.toBuilder()
        .systemPrompt(improvedSystemPrompt)
        .interceptor(slice.toolInterceptor()) // 未命中严格报错（也可使用 toolInterceptorWithFallback()）
        .build();

// 3. 并发运行评估套件（同时校验工具轨迹、预算上限与 LLM-as-a-Judge 语义裁判）：
Eval.Report report = Eval.suite("support-regression")
        .target(candidate)
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "回答准确礼貌，且明确引用了订单号"))
        .addCase(slice.toCase(
                "prod-case-42",
                Grader.calledTool("lookupOrder"),
                Grader.notContains("编造的退货政策")))
        .addCase("faq-7days", "退货周期是几天？", Grader.contains("7 天"))
        .concurrency(4)
        .run();

System.out.println(report.summary()); // 打印通过率、平均耗时与 KV-Cache 命中率报表
report.assertPassRate(0.95);          // 低于 95% 直接在 CI 构建中失败阻断合并
```

---

**← 上一篇：** [工作区文件沙箱、MCP 客户端与 IDE ACP 接入](workspace-mcp-acp.zh-CN.md) · **下一篇 →** [生产上线检查清单](production-checklist.zh-CN.md)
