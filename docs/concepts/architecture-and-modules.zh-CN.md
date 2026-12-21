# 架构分层、模块选型与执行生命周期

[English](architecture-and-modules.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

本文帮你用 5 分钟搞清楚：`ji-agent` 的 9 个纯星型实现模块（加零源码全家桶 `ji-agent`）分别解决什么问题、你该引哪几个包，以及一次请求在内核中是如何流转的。

---

## 1. 模块选型表：我的项目只需要引哪几个包？

`ji-agent` 采用围绕 `ji-agent-core` 的**纯星型拓扑**，所有可选扩展模块互相零依赖，服务端微服务永远不会被动引入不需要的脚本引擎、MCP SDK、YAML 解析器或本地文件工具。

| 你的业务场景 | 需要引入的 Maven 模块 | 额外引入的三方运行时依赖 |
|---|---|---|
| **常规后端微服务 Agent**：调用 Java/DB/HTTP `@Tool`、结构化输出、多轮会话、`ToolSearch`、`Compactor`、`Subagents` | `ji-agent-core` | **仅 1 个**：Jackson 3 (`tools.jackson.core:jackson-databind`) |
| **本地工作区文件与命令工具**：受限文件工具（`read`/`write`/`edit`/`grep`）、`bash`、`CommandRunner` + `SandboxPolicy`、`AGENTS.md` | `ji-workspace` | 无新增三方依赖 |
| **本地文件会话存储**：带崩溃尾行自愈与跨进程锁的 `JsonlSessionStore` | `ji-session-jsonl` | 无新增三方依赖 |
| **Agent Skills (`SKILL.md`)**：三层渐进式披露（`Skills`、`SkillSources`、BM25 `search_skills`） | `ji-skills` | `org.snakeyaml:snakeyaml-engine` 3.0+ (Apache-2.0) |
| **一站式全家桶**：同时需要 `core` + `workspace` + `session-jsonl` + `skills` | `ji-agent` | 零源码聚合包（传递 `ji-skills` 的 `snakeyaml-engine`） |
| **复杂批量工具编排**：让模型写沙箱 ES2024 脚本（`Promise.all` 并发过滤，中间数据不进上下文） | `ji-codemode` | GraalJS Community 25.6+ (MIT / UPL-1.0) |
| **连接外部 MCP Server**（Stdio 或 Streamable HTTP） | `ji-mcp` | 官方 `io.modelcontextprotocol.sdk:mcp` 2.2+ |
| **把你的 Java Agent 接入 JetBrains IDE / Zed 编辑器** | `ji-acp` | 无新增三方依赖 |
| **单元测试与 CI 门禁**：`MockChatModel`、VCR 录制回放、线上日志 `SessionReplay`、`Eval` 评测 | `ji-eval`（`<scope>test</scope>`） | 无新增三方依赖 |
| **Spring Boot 4.2+ 自动装配**：`application.yml` (`ji.*`) 声明式配置与 `@Tool` Bean 扫描 | `ji-spring-boot-starter` | Spring Boot 4 `autoconfigure` |

> **零后门纯净内核（ArchUnit 强制校验）**：`ji-agent-core` 内部严格保持 `ji.ai → ji.core → {ji.session, ji.middleware}` 单向无环依赖，禁止任何文件/子进程 I/O、禁止 SLF4J、公开签名零三方类型泄漏；所有内置中间件（`ji.middleware`）100% 仅使用 `ji.ai` 与 `ji.core` 的公开 API，证明用户扩展与官方中间件完全平权。

---

## 2. 三大扩展点对比：`AgentTool` vs `AgentInterceptor` vs `AgentPlugin`

| 扩展原语 | 职责定位 | 典型代表 |
|---|---|---|
| **`AgentTool<I>`**（或 `@Tool`） | 给大模型（或嵌套工具）增加一个可调用的具体动作 | 你的业务 `@Tool` 方法、`StandardTools`、`agent.asTool(...)`、`Handoff.to(...)` |
| **`AgentInterceptor`** | 环绕拦截 `Run / Turn / Model / Tool` 四个生命周期阶段，做护栏、缓存、审批、监控或升降级 | `Approval`、`Compactor`、`Interceptors.loopGuard(...)`、OpenTelemetry 埋点拦截器 |
| **`AgentPlugin`** | 构建期组合包：一次性向 `Agent.Builder` 批量注册一组工具、拦截器与系统提示词片段 | `Workspace`、`Skills`、`ToolSearch`、`Subagents`、`CodeMode`、`McpPlugin` |

---

## 3. 四阶段执行生命周期（`Run → Turn → Model → Tool`）

无论是单次调用 `agent.stream(...)` 还是多轮会话 `session.run(...)`，内核都严格按以下四层栈式环绕流程执行：

```mermaid
flowchart TD
    Caller["调用入口: agent.stream(prompt).complete()"]
    IRun["1. interceptRun (总预算控制、分布式追踪根 Span、并行输入安全护栏)"]
    ITurn["2. interceptTurn (轮次递增、Compactor 上下文压缩检查、softLanding 软着陆)"]
    IModel["3. interceptModel (挂载动态尾部上下文、连续报错升级强模型、HTTP/2 SSE 流式请求)"]
    CheckTools{"模型回复是否包含<br/>工具调用?"}
    Batch["ToolBatch 虚拟线程并发调度器<br/>只读/非破坏性工具分段并发执行;<br/>destructive 破坏性工具自动形成写后读串行屏障"]
    ITool["4. interceptTool (Approval 人工审批、死循环拦截、只读缓存、超大输出卸载)"]
    Exec["执行具体 AgentTool / @Tool (自动注入 RunContext 与 CancellationToken)"]
    Done["返回不可变 AgentResponse (最终文本、完整消息、分项 Token 账单、耗时指标)"]

    Caller --> IRun --> ITurn --> IModel --> CheckTools
    CheckTools -- "否 (输出最终回答)" --> Done
    CheckTools -- "是" --> Batch --> ITool --> Exec
    Exec -- "回填 ToolResult 进入下一轮 Turn" --> ITurn
    ITool -- "返回 ToolResult.suspended() (持久化挂起等待外部审批)" --> Done
```

### 虚拟线程并发工具调度如何兼顾速度与安全？

`Agent` 默认开启 `ToolExecutionMode.PARALLEL`：
* **非破坏性工具并发跑**：同一轮大模型同时发出多个查询工具（如查订单 + 查物流 + 查库存）时，自动在虚拟线程上并行执行。
* **破坏性工具自动建屏障**：标记了 `@Tool(destructive = true)`、`.destructive()` 或来自不可信远程 MCP（默认 `UNTRUSTED`）的工具，会自动形成**写后读（Read-After-Write）串行屏障**——等待前面所有并发读工具全部完成后单独串行执行，执行完毕后再放行后续工具，既不退化整批性能，又严防并发竞态。

---

**← 上一篇：** [Spring Boot 3.x 与手动 `@Bean` 接入](../getting-started/spring-boot-3-and-others.zh-CN.md) · **下一篇 →** [会话模型与可信上下文 (`RunContext`)](sessions-and-context.zh-CN.md)
