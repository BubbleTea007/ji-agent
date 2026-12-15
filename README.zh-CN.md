<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent logo" src="docs/logo.svg" width="120" height="120">
</picture>

# ji-agent

**轻量依赖、模块化的 Java 21 AI Agent SDK**

[![CI](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core)](https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[English](README.md) | **简体中文** | [Integration Guide](docs/integration-guide.md) | [完整接入文档 (中文)](docs/integration-guide.zh-CN.md)

</div>

> **设计灵感致谢**：`ji-agent` 的核心架构理念、Agent 执行循环、追加式会话日志（Append-Only Session Journal）、无损上下文压缩（Non-Destructive Compaction）以及可组合拦截器体系，**逻辑灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)**，并基于 **Java 21** 与 **Spring Boot 4** 最佳实践从零原生重构。

---

## 为什么选择 `ji-agent`？

* **核心模块仅 1 个运行时依赖**：`ji-agent-core` 仅依赖 `tools.jackson.core:jackson-databind`（Jackson 3）——零厂商 AI SDK、零 OkHttp、零 Kotlin、零 Reactor、零 SLF4J、零文件/进程 I/O。
* **原生 Java 21 实现**：直接基于 JDK `java.net.http.HttpClient` HTTP/2 SSE 流式传输、虚拟线程（Virtual Threads）、`sealed interface` 与 `record`。
* **源自 Pi 的微内核 Agent 原语**：
  * **KV-Cache 优先协议与流式调度**：全协议规范化键序 JSON 序列化、OpenAI Responses 前置 `developer` 缓存与 Anthropic 顶层自动缓存、`PARALLEL` 模式下非 destructive 工具分段并发执行、destructive 工具形成写后读（RAW）屏障，`ToolCallEnd` 流式增量事件，以及零依赖 `AgentResponse.Metrics`（`firstTokenMs`、`modelDurationMs`、`toolDurationMs`、`toolCalls`、`toolErrors`）与 `AgentResponse.cacheHitRate()`。
  * **统一 `Agent`、`AgentSession` 与 `Handoff`**：不可变线程安全的 `Agent` 蓝图，有状态 `AgentSession` 支持运行中 `steer()` 转向与 `followUp()` 追问队列、取消信号、轮次/超时/Token 预算护栏、`agent.asTool(...)` 子代理、对等 `Handoff` 交接，以及面向海量工具的零缓存击穿 `ToolSearch` 渐进式工具发现。
  * **四阶段栈式 `AgentInterceptor` 与零后门 `ji.middleware`**：对称的 `Run → Turn → Model → Tool` 环绕拦截链，配套零依赖内置运行时中间件（`Interceptors.dynamicContext`、`parallelGuard`、`offloadToolOutput`、`truncateToolOutput`、`cacheReadOnlyTools`、`loopGuard`、`toolPolicy` / `requireBefore`、`softLanding`、`verifyBeforeFinish`、`limitToolConcurrency`、`escalateModel`）、人机协同审批（`Approval` + `SignalBus`）、渐进式 `ToolSearch` 与无损 `Compactor`（物理隔离在 `ji.middleware` 包，仅调用公开 API）。
  * **线性追加式会话日志（`SessionManager`）**：支持尾行截断自愈的 JSONL 持久化，支持前缀 `fork()` 分叉、O(1) Header 元数据（`title`/`parentSession`/`parentEntryId`/`metadata`）、原子 `rename()`，以及支持中文/CJK 精准估算与错误现场保留的无损 `Compactor`。
  * **持久化挂起/恢复（`SessionCheckpoint`）**：唯一控制条目 `SessionEntry.Checkpoint` 与 `IDLE / SUSPENDED / INTERRUPTED` 三态恢复，值驱动的 `ToolResult.suspended(...)` 配合 `Approval.durable()`、对称双流入口 `AgentSession.resume()` / `resume(ResumeInput)` 与 `pendingExecution()`、尽力保留有效前缀且工具恢复为 at-least-once（绝无 exactly-once 承诺）、O(1) 尾行 `SessionStore.appendIfLeaf(...)` 认领、一次性 continuation stream、`SessionEvent.Evicted`，以及零后台线程的宿主驱动 `evictIdleOlderThan(...)` / `maxActiveSessions(...)`。
  * **无损用量与可插拔执行**：`AgentResponse.usageBreakdown` 按 `(source, provider, modelId)` 分组并提供 `AgentResponse.isSuspended()`，增量记录 `asTool` 子代理用量；`CommandRunner` + `SandboxPolicy`（`Workspace.withCommandRunner(...)`）对接容器/MicroVM，并以能力协商 fail-closed。
* **ArchUnit 强约束架构纯洁度与内核零反射**：4 个单向无环核心包（`ji.ai -> ji.core -> {ji.session, ji.middleware}`）、6 个零 Split Package 发布模块、零 `internal` 包，公共 API（含数组/泛型/父类/异常）零 Jackson / MCP 类型泄漏，且内核运行时与内置工具 0 反射（反射严格收口至用户可选的绑定适配器 `Schema`、`SchemaDeriver`、`TypeToken`、`JsonCodec` 与 `AgentTools`）。

---

## 模块总览

| 模块 | Maven 坐标 | 职责说明 |
|---|---|---|
| **BOM** | `io.github.bubbletea007:ji-bom` | 独立无父依赖的物料清单，统一对齐所有 `ji-*` 模块版本 |
| **核心引擎** | `io.github.bubbletea007:ji-agent-core` | 纯核心 SDK（零文件/进程 I/O、公共类型零 Jackson 注解）：`ji.ai`（OpenAI Responses/Chat、Anthropic、Gemini HTTP/2 SSE `ChatModel`、`Chain`、`Models`、`HttpInterceptor`、`ModelRegistry`）、`ji.core`（`Agent`、粘性 `Handoff` `AgentSession`、`RunContext`、`@Tool`、结构化输出、`AgentInterceptor`、`Approval`、`SessionCheckpoint`、`UsageKey`）、`ji.middleware`（`Interceptors`、`Compactor`、`ToolSearch`、`SignalBus`）与 `ji.session`（线性 `SessionManager`、`SessionStore`） |
| **工作区与存储** | `io.github.bubbletea007:ji-agent` | 可组合 `Workspace` 插件（默认 `READ_ONLY` 的路径受限文件工具 `read`/`write`/`edit`/`ls`/`find`/`grep`，以及需显式开启、由可插拔 `CommandRunner` + `SandboxPolicy` 驱动的 `bash`；`WorkspaceResources` 自动发现 `AGENTS.md`/`SKILL.md`）与 `JsonlSessionStore`（O(1) 尾行条件追加、原子 Header 更新、尾行自愈） |
| **MCP 客户端** | `io.github.bubbletea007:ji-mcp` | 独立 Model Context Protocol 客户端桥接（`McpPlugin`、`McpConnection`），同时支持传统 Session 与 Stateless `2026-07-28` 协议，远端工具注解默认 `UNTRUSTED` |
| **ACP v1 协议** | `io.github.bubbletea007:ji-acp` | 零新增依赖的 Agent Client Protocol（ACP v1）JSON-RPC 2.0 服务端（`AcpServer`、`AcpClient`、`AcpSessionFactory`），通过 NDJSON stdio 将任意 `Agent` / `SessionManager` 接入 JetBrains IDE 与 Zed |
| **测试与评估** | `io.github.bubbletea007:ji-eval` | 零新增依赖的 Agent 测试与 CI 评估套件（`MockChatModel`、`Vcr`、`RecordingChatModel` 与 `RecordingTools` 双向 VCR JSONL 录制/回放、`Grader` 轨迹/组合子与 LLM-as-a-Judge、虚拟线程并发 `Eval` 套件与 JSON 报告） |
| **Spring Boot 4** | `io.github.bubbletea007:ji-spring-boot-starter` | Spring Boot 4 自动装配：声明式多模型 `ji.models.<name>.*` Bean、`ModelsBuilderCustomizer`、`@Scope("prototype") Agent.Builder`、单例 `Agent`、`ModelRegistry`、`Compactor`、零额外依赖 Micrometer `Observation` 监控、`AgentBuilderCustomizer` / `SessionManagerBuilderCustomizer` 及代理安全（JDK + CGLIB）`@Tool` 扫描；`Workspace`/`JsonlSessionStore` 依赖可选 `ji-agent`，`McpPlugin` 依赖可选 `ji-mcp`（缺依赖 fail-fast） |

---

## 安装引入

**环境要求**：Java 21+（如使用 `ji-spring-boot-starter`，需 Spring Boot 4.x）。

### Maven

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.4.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <!-- 纯核心 SDK（仅依赖 Jackson 3） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- 可选：Workspace 工具集、AGENTS.md/SKILL.md 与 JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- 可选：独立 MCP 客户端桥接（Session + Stateless 2026-07-28） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- 可选：Agent Client Protocol（ACP v1）IDE stdio 服务端 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- 可选（通常用于 test 作用域）：Agent 测试桩、VCR 录制回放与 CI 评估套件 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-eval</artifactId>
    <scope>test</scope>
  </dependency>

  <!-- 可选：Spring Boot 4 自动装配 Starter -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

---

## 快速开始

### 1. 两行代码启动 Agent

```java
Agent agent = Agent.of(Models.openai("gpt-6.2-sol").build(), "You are a concise Java assistant.");
System.out.println(agent.run("用两句话解释 Java 21 虚拟线程。").text());
```

### 2. 零样板 `@Tool` 绑定与流式输出

```java
public final class WeatherService {
    @Tool(value = "查询城市天气预报", readOnly = true)
    public String forecast(@Description("城市名称") String city, Optional<Integer> days) {
        return city + ": 晴 (" + days.orElse(1) + "天)";
    }
}

Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build())
        .systemPrompt("你是一个严谨的 Java 助手。")
        .toolsFrom(new WeatherService())
        .build();

AgentResponse response = agent.stream("杭州今天天气怎么样？")
        .onText(System.out::print)
        .complete();
```

### 3. 接入 OpenAI 兼容厂商（DeepSeek / OpenRouter）、重试与降级

```java
ChatModel resilient = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .interceptor(HttpInterceptor.beforeRequest(call -> call.withBody("custom_param", true)))
        .build()
        .withRetry(3)
        .withFallback(backupModel);
```

### 4. 可组合 `Workspace`、线性会话、前缀 `fork()` 与无损压缩

```java
Workspace ws = Workspace.of(Path.of(".")).readOnly();

Agent agent = Agent.builder(resilient)
        .plugin(ws)
        .interceptor(Compactor.of(fastModel))
        .build();

try (SessionManager sessions = ws.sessions(agent)
                .modelRegistry(ModelRegistry.of(resilient, fastModel))
                .build();
        AgentSession session = sessions.open("session-1")) {
    session.run("设计认证模块方案。");
    String checkpointId = sessions.leafId("session-1");
    session.run("尝试 OAuth2 方案。");

    // 从任意检查点前缀 fork 新会话，原会话历史完整无损
    try (AgentSession alt = sessions.fork(session, checkpointId, "session-1-passkeys")) {
        alt.run("现在改为评估 Passkeys 方案。");
    }
}
```

### 5. Spring Boot 4 声明式多模型配置

```yaml
ji:
  models:
    reasoner:
      provider: deepseek
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro
      extra-body:
        thinking:
          type: enabled
      reasoning: true
      max-retries: 2
      primary: true
    claude:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
      model: claude-sonnet-5-5
  agent:
    system-prompt: "You are Ji."
    executor-mode: auto                    # auto | spring | virtual
  workspace:
    path: ./workspace
    tools: read-only
  session:
    dir: ./sessions
```

---

## 文档导航

* **[完整接入文档 (简体中文)](docs/integration-guide.zh-CN.md)** —— 涵盖依赖选型、多模型接入、工具与结构化输出、四阶段拦截器、人机审批、线性会话与无损压缩、工作区安全沙箱、MCP / ACP / Eval、Spring Boot 4 完整配置、错误码与 ArchUnit 架构边界。
* **[Complete Integration Guide (English)](docs/integration-guide.md)** —— Complete English integration manual.
* **可运行示例**：[`examples/`](examples/src/main/java/io/github/bubbletea007/ji/examples)（`MinimalAgentExample`、`CompatibleProviderExample`、`AcpStdioExample`）。

---

## 本地构建与校验

```bash
./mvnw clean verify
```

---

## 开源协议与致谢

本项目基于 [MIT License](LICENSE) 开源。详见 [NOTICE](NOTICE) —— 核心设计灵感源自 [earendil-works/pi](https://github.com/earendil-works/pi)。
