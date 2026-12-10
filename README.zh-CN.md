<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent logo" src="docs/logo.svg" width="120" height="120">
</picture>

# ji-agent

**极致精简、面向生产环境的 Java 21 AI Agent SDK**

[![CI](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core)](https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[English](README.md) | **简体中文** | [Integration Guide](docs/integration-guide.md) | [完整接入文档 (中文)](docs/integration-guide.zh-CN.md)

</div>

> **设计灵感致谢**：`ji-agent` 的核心架构理念、Agent 执行循环、追加式树形会话（Append-Only Session Tree）、无损上下文压缩（Non-Destructive Compaction）以及可组合钩子体系，**逻辑灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)**，并基于 **Java 21** 与 **Spring Boot 4** 最佳实践从零原生重构。

---

## 为什么选择 `ji-agent`？

* **核心模块仅 1 个运行时依赖**：`ji-agent-core` 仅依赖 `tools.jackson.core:jackson-databind`（Jackson 3）——零厂商 AI SDK、零 OkHttp、零 Kotlin、零 Reactor、零 SLF4J、零文件/进程 I/O。
* **原生 Java 21 实现**：直接基于 JDK `java.net.http.HttpClient` HTTP/2 SSE 流式传输、虚拟线程（Virtual Threads）、`sealed interface` 与 `record`。
* **源自 Pi 的核心 Agent 原语**：
  * **统一 `Agent` 与 `AgentSession`**：不可变线程安全的 `Agent` 蓝图，有状态的 `AgentSession` 支持运行中 `steer()` 转向与 `followUp()` 追问队列、取消信号、轮次/超时/Token 预算护栏，以及通过 `agent.asTool(...)` 组合嵌套子代理。
  * **四阶段栈式 `AgentInterceptor`**：对称的 `Run → Turn → Model → Tool` 环绕拦截链，支持请求/响应改写、工具守卫、人机协同审批（`Approval` + `SignalBus`）与惰性上下文压缩。
  * **追加式树形会话（`SessionManager`）**：崩溃自愈 JSONL 持久化，支持 `navigateWithSummary` 分支跳转、`fork` 分叉、`ContextEdit` 上下文编辑、`label` 标签、`rename` 重命名、无损 `Compactor`（阈值+溢出自动恢复）以及 `SessionHook`。
* **ArchUnit 强约束架构纯洁度**：3 个扁平无环核心包（`ji.ai`、`ji.core`、`ji.session`），零 `internal` 包，公共 API（含递归泛型签名）零 Jackson / MCP 类型泄漏。

---

## 模块总览

| 模块 | Maven 坐标 | 职责说明 |
|---|---|---|
| **BOM** | `io.github.bubbletea007:ji-bom` | 独立无父依赖的物料清单，统一对齐所有 `ji-*` 模块版本 |
| **核心引擎** | `io.github.bubbletea007:ji-agent-core` | 纯核心 SDK（零文件/进程 I/O）：原生 OpenAI（Chat/Responses）、Anthropic 与 Google Gemini HTTP/2 SSE `ChatModel`、`Models`、`ProviderHook`、`ModelRegistry`、`Agent`、`AgentSession`、`Handoff`、`@Tool`、结构化输出、`AgentInterceptor`、`Approval`、`SignalBus`、`SessionManager`、`Compactor` |
| **开箱即用扩展** | `io.github.bubbletea007:ji-agent` | 可组合 `Workspace` 插件（`StandardTools` 沙箱化文件/命令工具、`WorkspaceResources` 自动发现 `AGENTS.md`/`SKILL.md`）、`JsonlSessionStore` 以及可选 MCP 客户端桥接（`McpPlugin`） |
| **ACP v1 协议** | `io.github.bubbletea007:ji-acp` | 零新增依赖的 Agent Client Protocol（ACP v1）JSON-RPC 2.0 服务端（`AcpServer`、`AcpClient`、`AcpSessionFactory`），通过 NDJSON stdio 将任意 `Agent` / `SessionManager` 接入 JetBrains IDE 与 Zed |
| **测试与评估** | `io.github.bubbletea007:ji-eval` | 零新增依赖的 Agent 测试与 CI 评估套件（`MockChatModel`、`RecordingChatModel` VCR JSONL 录制/回放、`Grader` 轨迹断言与 LLM-as-a-Judge、虚拟线程并发 `Eval` 套件） |
| **Spring Boot 4** | `io.github.bubbletea007:ji-spring-boot-starter` | Spring Boot 4 自动装配：声明式多模型 `ji.models.<name>.*` Bean（OpenAI/Anthropic/Gemini）、`ModelRegistry`、`Workspace`、`SessionManager`、`Compactor`、声明式 `McpPlugin`（`ji.mcp.servers.*`）、事件监听器及代理安全的 `@Tool` Bean 自动扫描 |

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
      <version>0.3.0</version>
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

  <!-- 可选：Workspace 工具集、AGENTS.md/SKILL.md、JsonlSessionStore 与 MCP 桥接 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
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
Agent agent = Agent.of(Models.openai("gpt-5-mini").build(), "You are a concise Java assistant.");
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

Agent agent = Agent.builder(Models.openai("gpt-5-mini").build())
        .systemPrompt("你是一个严谨的 Java 助手。")
        .toolsFrom(new WeatherService())
        .build();

AgentResponse response = agent.stream("杭州今天天气怎么样？")
        .onText(System.out::print)
        .complete();
```

### 3. 接入 OpenAI 兼容厂商（DeepSeek / OpenRouter）、重试与降级

```java
ChatModel resilient = Models.compatible("https://api.deepseek.com/v1", "deepseek-reasoner")
        .provider("deepseek")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .dialect(Models.Dialect.DEEPSEEK)
        .hook(ProviderHook.mutateBody((body, req) -> body.put("custom_param", true)))
        .build()
        .withRetry(3)
        .withFallback(backupModel);
```

### 4. 可组合 `Workspace`、树形会话与无损压缩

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

    // 回到检查点并附带分支摘要，历史记录完整保留不丢失
    sessions.navigateWithSummary(session, checkpointId, "已评估 OAuth2 方案。", null);
    session.run("现在改为评估 Passkeys 方案。");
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
      model: deepseek-reasoner
      dialect: deepseek
      reasoning: true
      max-retries: 2
      primary: true
    claude:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
      model: claude-sonnet-4-6
  agent:
    system-prompt: "You are Ji."
  workspace:
    path: ./workspace
    tools: read-only
  session:
    dir: ./sessions
```

---

## 文档导航

* **[完整接入文档 (简体中文)](docs/integration-guide.zh-CN.md)** —— 涵盖依赖选型、多模型接入、工具与结构化输出、四阶段拦截器、人机审批、树形会话与无损压缩、工作区安全沙箱、MCP 集成、Spring Boot 4 完整配置与生产检查清单。
* **[Complete Integration Guide (English)](docs/integration-guide.md)** —— Complete English integration manual.
* **可运行示例**：[`examples/`](examples/src/main/java/io/github/bubbletea007/ji/examples)（`MinimalAgentExample`、`DeepSeekDialectExample`、`AcpStdioExample`）。

---

## 本地构建与校验

```bash
./mvnw clean verify
```

---

## 开源协议与致谢

本项目基于 [MIT License](LICENSE) 开源。详见 [NOTICE](NOTICE) —— 核心设计灵感源自 [earendil-works/pi](https://github.com/earendil-works/pi)。
