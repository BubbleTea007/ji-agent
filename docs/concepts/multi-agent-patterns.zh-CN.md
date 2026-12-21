# 多 Agent 协作模式选型（`asTool`、`Handoff`、`Subagents`）

[English](multi-agent-patterns.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

`ji-agent-core` 在零外部依赖下内置了**三种正交的多 Agent 协作原语**。选型的唯一标准是：**子任务是否共享主对话历史，以及是否需要后台并发执行。**

---

## 1. 一张表选对多 Agent 协作原语

| 对比维度 | `agent.asTool(...)` | `Handoff.to(...)` | `Subagents` (`AgentPlugin`) |
|---|---|---|---|
| **执行拓扑** | 同步单次 RPC（父等待子返回结论） | 平级移交会话控制权（多轮粘性专家） | 基于 Java 21 虚拟线程的异步后台 Fork-Join |
| **对话历史隔离性** | **独立子上下文**（中间查资料过程不污染主 Agent） | **共享同一份会话历史**（`session.agent()` 直接切换为新专家） | 每个子任务拥有独立子会话（支持按 `task_id` 继续追问） |
| **最适合的业务场景** | 把耗费多步检索的子任务委派出去，主 Agent 只收精简摘要 | 智能客服分诊路由（`导诊台 → 账单专家 ↔ 技术支持`） | 主控同时派发 4 个调研/代码审计子任务，按 `ALL` 或 `ANY` 汇合 |
| **取消、身份与计费治理** | 自动继承 `CancellationToken`、`RunContext`，分项汇总 `usageBreakdown` | `maxHandoffs` 防死循环乒乓；会话级安全/审批拦截器跨交接不可降级 | 父任务结束/超时/取消时**自动强杀全部孤儿子代理**，Token 绝不重复计费 |

```mermaid
flowchart LR
    subgraph P1["1. agent.asTool (同步委派)"]
        Lead1["主 Agent"] -- "像调普通工具一样调用" --> Sub1["调研子 Agent (独立上下文)"]
        Sub1 -- "仅返回最终结论" --> Lead1
    end
    subgraph P2["2. Handoff.to (粘性控制权交接)"]
        Triage["分诊 Agent"] -- "移交当前会话主导权" --> Billing["账单专家 Agent (共享历史，接管后续轮次)"]
    end
    subgraph P3["3. Subagents (异步虚拟线程并发)"]
        Coord["协调者 Agent"] -- "spawn_agent 并发派发" --> W["后台子代理 1..N"]
        W -- "await_agent (ALL / ANY 汇合)" --> Coord
    end
```

---

## 2. 模式一：同步子代理委派（`agent.asTool`）

一行代码把任意 `Agent` 包装成一个普通工具。非常适合子任务需要翻阅大量文档或反复试错、而你不希望这些中间噪音撑爆主 Agent 上下文窗口的场景：

```java
Agent docResearcher = Agent.builder(fastModel)
        .systemPrompt("检索内部知识库，用不超过 3 条要点总结结论并附上出处。")
        .tools(searchDocsTool, readDocTool)
        .maxTurns(8)
        .build();

Agent leadArchitect = Agent.builder(strongModel)
        .systemPrompt("你负责总体架构方案设计，细节资料查询请委派给 research_docs 工具。")
        .tool(docResearcher.asTool("research_docs", "委派内部文档检索与归纳子任务"))
        .build();
```

---

## 3. 模式二：共享历史平级交接（`Handoff.to`）

`Handoff` 会在同一份 `AgentSession` 上把主导权移交给目标专家；交接完成后，用户发来的下一句消息会**直接路由给新专家**（粘性会话）：

```java
import io.github.bubbletea007.ji.core.Handoff;

Agent billingSpecialist = Agent.builder(strongModel)
        .systemPrompt("你是账单与退款处理专家。")
        .toolsFrom(billingService)
        .build();

Agent triageAgent = Agent.builder(fastModel)
        .systemPrompt("接待用户咨询；遇到扣款或退款问题请立即转交账单专家。")
        .tool(Handoff.to("transfer_to_billing", "将当前对话转交给账单专家", billingSpecialist))
        .maxHandoffs(5) // 防止专家之间无限互相踢皮球
        .build();

try (AgentSession session = triageAgent.newSession()) {
    session.run("我的订单 ORD-42 被扣了两次钱。");
    // triageAgent 自动交接给 billingSpecialist 并由账单专家直接回复！
    // 下一轮用户追问会直接由 billingSpecialist 接管处理：
    session.run("对，麻烦帮我把多扣的那笔退掉。");
}
```

> **双向交接图（`账单专家 <-> 分诊台`）**：使用 `Supplier<Agent>` 重载 `Handoff.to(name, desc, () -> triageAgent)` 即可轻松构建环形转接图。外层会话/单次请求挂载的安全护栏与审批拦截器在交接后依然强制生效，不会被目标专家绕过。

---

## 4. 模式三：异步虚拟线程并发子代理（`Subagents`）

`Subagents`（位于 `ji.middleware`）向协调者暴露三个结构化并发工具：`spawn_agent`、`await_agent`（支持阻塞等待或 `timeout_seconds=0` 非阻塞轮询快照）与 `cancel_agent`：

```java
import java.time.Duration;
import io.github.bubbletea007.ji.middleware.Subagents;

Subagents team = Subagents.builder()
        .agent("researcher", "并行梳理模块代码结构并标注精确行号", docResearcher)
        .agent("security_auditor", "专项审计 SQL 注入、越权与沙箱逃逸风险", auditorAgent)
        .maxConcurrent(4)
        .maxTotalSpawns(16)
        .defaultSubagentTimeout(Duration.ofMinutes(2))
        .build();

Agent coordinator = Agent.builder(strongModel)
        .systemPrompt("对独立子模块并发派发专家调研，汇合结果后输出综合报告。")
        .plugin(team)
        .build();
```

* **保留上下文追问**：协调者可以把已完成的 `task_id` 再次传给 `spawn_agent`，在子代理原有上下文基础上继续深入追问。
* **零孤儿线程泄漏**：一旦父请求结束、超时或被用户点“停止”取消，所有仍在后台运行的子代理都会被自动取消并回收。

---

**← 上一篇：** [工具开发与渐进式发现选型](tools-and-discovery.zh-CN.md) · **下一篇 →** [大模型厂商接入、企业网关与容错路由](../guides/model-providers.zh-CN.md)
