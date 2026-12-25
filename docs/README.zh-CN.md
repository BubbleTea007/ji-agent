# `ji-agent` 文档中心

[English](README.md) | **简体中文** | [返回项目主页](../README.zh-CN.md)

欢迎查阅 `ji-agent` 官方文档。我们将文档拆分为 **快速上手 → 核心概念与选型 → 生产对接实战 → 权威参考** 四个渐进层次，帮你从“3 分钟跑通第一段代码”平滑过渡到“多租户微服务生产上线”。

---

## 1. 快速上手（5 分钟破冰）

第一次接触 `ji-agent`？从这里按你的技术栈任选一篇开始：

* **[纯 Java 21 5 分钟快速上手](getting-started/quickstart-java.zh-CN.md)** — Maven/Gradle 配置、零 API Key 离线跑通、真实大模型流式调用、`@Tool` 编译参数 `-parameters` 避坑与结构化输出。
* **[Spring Boot 4 Web 快速上手](getting-started/quickstart-spring-boot.zh-CN.md)** — 端到端完整闭环：`application.yml` + `@Tool` 业务 Bean + `RunContext` 注入登录身份 + `SseEmitter` 流式 `@RestController`。
* **[Spring Boot 3.x 与手动 `@Bean` 接入指南](getting-started/spring-boot-3-and-others.zh-CN.md)** — 存量 Spring Boot 3.x、Quarkus、Micronaut 项目如何通过 15 行配置无缝使用 `ji-agent-core`（Jackson 2 与 Jackson 3 同进程零冲突共存）。

---

## 2. 核心概念与选型决策（15 分钟建立心智）

通过架构图与对比表，快速看懂各个核心原语的边界与选型依据：

* **[架构分层、模块选型与执行生命周期](concepts/architecture-and-modules.zh-CN.md)** — 8 个实现模块 + 零源码 `ji-agent` 聚合包按需选型表，以及一次请求经过 `Run → Turn → Model → Tool` 的完整流转图。
* **[会话模型与可信上下文 (`RunContext`)](concepts/sessions-and-context.zh-CN.md)** — 何时用无状态 `Agent.run(...)`、内存 `AgentSession` 或持久化 `SessionManager`？如何在虚拟线程并发工具中安全传递 `userId`/`tenantId`（告别 `ThreadLocal`）？
* **[工具开发与渐进式发现选型](concepts/tools-and-discovery.zh-CN.md)** — 一张表选对 `@Tool`、`AgentTool`、`ToolSearch`（百级工具按需检索）、`Skills`（`SKILL.md` 规范）与沙箱 `CodeMode`（GraalJS 脚本编排）。
* **[多 Agent 协作模式选型](concepts/multi-agent-patterns.zh-CN.md)** — 同步子代理 `agent.asTool(...)`、共享历史平级交接 `Handoff.to(...)` 与异步虚拟线程 `Subagents` 的适用场景对比。

---

## 3. 生产对接实战指南（按场景抄作业）

面向真实后端工程任务的端到端代码示例：

* **[大模型厂商接入、企业网关与容错路由](guides/model-providers.zh-CN.md)** — OpenAI、Anthropic、Gemini，以及 **DeepSeek、阿里云百炼（通义千问）、智谱 GLM、Kimi、本地 Ollama/vLLM**、内网 mTLS `HttpClient`、动态 Token 注入与重试降级链。
* **[自定义数据库 / Redis 会话存储 (`SessionStore`)](guides/custom-session-store.zh-CN.md)** — 不落本地文件！利用零反射 `SessionEntry.toJson()` / `fromJson()`，用 ~50 行代码将会话与检查点存入 PostgreSQL / MySQL / Redis。
* **[人机协同审批实战 (`Approval`)](guides/human-in-the-loop.zh-CN.md)** — 进程内同步审批（`Approval.Handler`）vs 无状态多实例微服务跨重启挂起与 HTTP `/approve` 恢复接口（`Approval.durable()`）。
* **[运行护栏、预算控制与无损上下文压缩](guides/guardrails-and-compaction.zh-CN.md)** — Token/轮次硬预算、并行输入护栏、死循环熔断、超大工具输出卸载与 `Compactor` 自动摘要压缩。
* **[工作区文件沙箱、MCP 客户端与 IDE ACP 接入](guides/workspace-mcp-acp.zh-CN.md)** — 受限文件工具、插拔容器级 `CommandRunner` + `SandboxPolicy`、连接外部 MCP Server（`ji-mcp`）以及接入 JetBrains / Zed IDE（`ji-acp`）。
* **[单元测试、VCR 录制回放与 CI 评估门禁](guides/testing-and-eval.zh-CN.md)** — 用 `MockChatModel` 写零网络单测、用 VCR 冻结模型与工具 I/O、用 `SessionReplay` 把线上故障 JSONL 5 行代码变成 CI 回归用例。
* **[生产上线检查清单](guides/production-checklist.zh-CN.md)** — 多租户隔离、OpenTelemetry / Micrometer 链路追踪、Spring 线程池上下文传播与安全红线。

---

## 4. 权威参考与 AI 辅助接入

* **[Spring Boot `ji.*` 全量配置项参考](reference/spring-properties.zh-CN.md)** — 所有 YAML 配置项的类型、默认值、生效条件与启动期诊断说明。
* **[错误码 (`JiException.Code`) 与事件字典](reference/exceptions-and-events.zh-CN.md)** — 11 类标准错误码的可重试性与捕获建议，以及 `AgentEvent` / `SessionEvent` 全事件速查。
* **[安全威胁模型](reference/security-model.zh-CN.md)** — 明确说明文件隔离、`bash` 执行、`CodeSandbox` 与远程 MCP 注解的安全边界与不设防区域。
* **[官方 AI 接入技能包 (`SKILL.md`)](skill/ji-agent/SKILL.md)** 与 **[`llms.txt`](../llms.txt)** — 将 `docs/skill/ji-agent` 放入你业务项目的 `.agents/skills/`，让 Claude Code、Cursor 或 Antigravity 零幻觉生成符合最佳实践的 `ji-agent` 代码。
* **[内核设计归档（面向框架贡献者）](reference/internals/v0.4-recovery-rfc.md)** — 持久化单检查点恢复状态机与控制面冻结规范。
