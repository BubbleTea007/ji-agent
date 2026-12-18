# 运行护栏、预算控制与无损上下文压缩

[English](guardrails-and-compaction.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

没有护栏的 Agent 上线后极易遇到三大顽疾：死循环反复调同一个报错工具、单次工具返回几兆日志撑爆上下文、长对话超窗口直接报 400。`ji-agent` 在 `Agent.Builder` 硬预算之外，通过 `Interceptors` 与 `Compactor`（`ji.middleware`）提供了完整的生产防护网。

---

## 1. 四道硬预算防线（上线必配）

在生产环境中务必显式配置硬上限，确保极端情况下确定性地以 `JiException.Code.BUDGET_EXCEEDED` 或 `TIMEOUT` 熔断兜底：

```java
Agent agent = Agent.builder(model)
        .maxTurns(25)                       // 单次请求最大“模型-工具”往返轮数（默认 50，0 为不限）
        .maxHandoffs(5)                     // 单次请求最大专家转接次数（默认 10）
        .maxTotalTokens(120_000)            // 单次请求累计总 Token 上限（自动汇总子 Agent 消耗）
        .runTimeout(Duration.ofSeconds(60)) // 单次请求端到端总超时
        .build();
```

---

## 2. 开箱即用的十种生产拦截器（`Interceptors`）

所有拦截器均可通过 `.andThen(...)` 链式自由组合：

| 拦截器工厂方法 | 解决的生产痛点 |
|---|---|
| `Interceptors.dynamicContext(call -> ...)` | **动静分离保缓存**：把当前时间、轮次余量等易变信息挂在当轮请求尾部，不改 `systemPrompt`（100% 保住前缀 KV-Cache）且不污染持久化历史 |
| `Interceptors.parallelGuard(call -> ...)` | **零延迟并行输入审核**：与大模型流式请求并发跑安全风控检查；合规请求零额外耗时，违规瞬间掐断流并抛 `Code.GUARDRAIL` |
| `Interceptors.loopGuard(maxRepeats)` | **死循环熔断**：检测模型用完全相同的参数重复调用同一工具，超过阈值直接返回纠偏提示 |
| `Interceptors.requireBefore("refund", "lookup")` | **时序前置守卫**：强制模型必须先调查询核实工具，才允许调写操作工具（复杂状态机可用 `toolPolicy`） |
| `Interceptors.offloadToolOutput(maxChars, store)` | **超大返回卸载**：工具返回超过如 32KB 时自动转存外部存储/工作区文件，上下文中仅留摘要与引用指针（纯内存截断可用 `truncateToolOutput`） |
| `Interceptors.cacheReadOnlyTools(ttl, maxEntries)` | **只读工具结果缓存**：拦截短时间内重复的只读查询（注意：多租户环境下严禁跨租户共享同一个缓存实例！） |
| `Interceptors.softLanding(turnThreshold, timeThreshold)` | **预算软着陆**：在即将撞上 `maxTurns` 或 `runTimeout` 硬墙前自动提醒模型停止调工具并汇总当前已知结论 |
| `Interceptors.verifyBeforeFinish(maxRetries, check)` | **完成前强制验收**：在模型准备结束回复前运行确定性校验（如语法/单测检查），不通过则打回重修 |
| `Interceptors.escalateModel(strongModel, errorStreak)` | **动态升级强模型**：平时用高性价比轻量模型，连续发生工具错误时自动无感升级为旗舰推理模型 |
| `Interceptors.limitToolConcurrency(maxPermits)` | **工具并发信号量限流**：限制单次并发工具数，保护下游数据库连接池不被瞬间打满 |

```java
import java.time.Duration;
import java.time.Instant;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.middleware.Interceptors;

AgentInterceptor productionStack = Interceptors.dynamicContext(
                call -> "当前 UTC 时间: " + Instant.now() + " (第 " + call.turn() + " 轮)")
        .andThen(Interceptors.parallelGuard(
                call -> call.inputMessages().toString().contains("DROP TABLE") ? "拦截高危 SQL 输入" : null))
        .andThen(Interceptors.truncateToolOutput(32_000))
        .andThen(Interceptors.loopGuard(3))
        .andThen(Interceptors.softLanding(18, Duration.ofSeconds(45)))
        .andThen(Interceptors.escalateModel(strongModel, 2));

Agent agent = Agent.builder(fastModel)
        .interceptor(productionStack)
        .maxTurns(20)
        .runTimeout(Duration.ofSeconds(60))
        .build();
```

---

## 3. 无损上下文自动压缩（`Compactor`）

在几十轮的长会话中，`Compactor` 能在**绝不删改 `SessionStore` 底层原始历史流水**的前提下，将投影给大模型的上下文维持在窗口安全水位内：

1. **预防性阈值触发**：内置精准的中文/CJK Token 估算，当历史逼近 `contextWindow - reserveTokens` 时自动调用轻量模型摘要旧消息，原样保留最近 `keepRecentTokens` 的对话（并在摘要中显式保留 `TOOL_ERROR` 失败记录，防止模型重蹈覆辙）。
2. **超长报错自愈重试**：万一估算偏差触发了模型服务端的上下文超长错误，`Compactor` 会自动强制推进压缩（含超大工具结果尾部）并无感重试当前轮次。

```java
import io.github.bubbletea007.ji.middleware.Compactor;

// 1. 挂载为拦截器实现全自动无感压缩：
Compactor compactor = Compactor.of(fastSummarizerModel, 16_384, 20_000)
        .withContextWindow(128_000);

Agent agent = Agent.builder(primaryModel)
        .interceptor(compactor)
        .build();

// 2. 也可在用户主动触发（如前端点击“整理上下文”）时手动生成并写入 SessionManager：
compactor.summarize(session.messages(), "保留所有涉及的订单号、文件路径与最终结论")
        .ifPresent(c -> sessions.compact(session, c));
```

---

**← 上一篇：** [人机协同审批实战 (`Approval`)](human-in-the-loop.zh-CN.md) · **下一篇 →** [工作区文件沙箱、MCP 客户端与 IDE ACP 接入](workspace-mcp-acp.zh-CN.md)
