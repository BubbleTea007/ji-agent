<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="112" height="112">
</picture>

# ji-agent

### 仅 1 个核心依赖的 Java 21 AI Agent 运行时

持久化会话与断点续跑 · 人机审批挂起恢复 · Agent Skills（`SKILL.md`）· MCP · JetBrains & Zed ACP

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <img alt="Java 21+" src="https://img.shields.io/badge/Java-21%2B-1f2328">
  <img alt="核心依赖: 1" src="https://img.shields.io/badge/Core%20Deps-1%20(Jackson%203)-1f2328">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <a href="README.md">English</a> &nbsp;·&nbsp;
  <strong>简体中文</strong> &nbsp;·&nbsp;
  <a href="docs/integration-guide.zh-CN.md">完整接入文档</a> &nbsp;·&nbsp;
  <a href="examples/src/main/java/io/github/bubbletea007/ji/examples">运行示例</a>
</p>

</div>

---

```text
$ ./mvnw dependency:tree -pl ji-agent-core -Dscope=runtime
io.github.bubbletea007:ji-agent-core:jar:0.5.0
\- tools.jackson.core:jackson-databind:jar:3.3.1:compile
   +- com.fasterxml.jackson.core:jackson-annotations:jar:2.23:compile
   \- tools.jackson.core:jackson-core:jar:3.3.1:compile
```

> 零厂商 AI SDK · 零 OkHttp · 零 Kotlin · 零 Reactor · 零 SLF4J · 内核运行时零反射 —— 纯原生 JDK 21 `HttpClient` HTTP/2 SSE 与虚拟线程驱动，由 ArchUnit 在每次构建中强制守护。

```java
Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build())
        .systemPrompt("你是一个严谨的 Java 工程助手。")
        .toolsFrom(new OrderService())                                    // @Tool 零样板绑定
        .plugin(Skills.from(SkillSources.workspace(Path.of("."))))        // .agents/skills 渐进式披露
        .interceptor(Approval.durable().forDestructive().build())         // 跨重启人机审批挂起/恢复
        .build();

agent.stream("审计订单 #42，若存在重复扣款则发起退款。")
        .onText(System.out::print)
        .complete();
```

---

## 架构一览

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent 运行时架构图" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

### 核心设计

* **单依赖纯净内核，ArchUnit 强制守护** — 4 个无环核心包（`ji.ai → ji.core → {ji.session, ji.middleware}`），7 个零 Split Package 发布模块，公开 API 零三方泄漏，内核零文件/进程 I/O。
* **KV-Cache 优先、Code Mode 与渐进式发现** — 全协议规范键序 JSON 序列化与提示词前缀缓存；内置 `ToolSearch`、`agentskills.io` 规范 `Skills`（`SKILL.md` + BM25 `search_skills`）、异步虚拟线程 `Subagents`，以及独立沙箱 `ji-codemode`（`Promise.all` 并发编排），复杂多工具任务不撑爆上下文。
* **持久化会话与人机审批挂起/恢复** — 线性追加式 JSONL 日志（尾行自愈、前缀 `fork()`）、CJK 精准估算的无损 `Compactor`，以及支持跨进程重启恢复的 `Approval.durable()`。
* **四阶段可组合拦截器** — 对称 `Run → Turn → Model → Tool` 环绕拦截链，内置生产级护栏（`parallelGuard`、`loopGuard`、`softLanding`、`verifyBeforeFinish`、`offloadToolOutput`、`cacheReadOnlyTools`、`escalateModel`）。
* **全协议与 IDE 原生接入** — 支持 OpenAI（Responses / Chat）、Anthropic、Gemini 与 DeepSeek / OpenRouter 等兼容厂商，原生支持图片与 PDF/文档多模态（`Content.image`/`pdf`/`document`）；独立 `ji-mcp`（Session + Stateless）与零额外依赖 `ji-acp`（直连 JetBrains IDE 与 Zed）。
* **原生 Java 21、VCR/JSONL 回放评测与 Spring Boot 4** — 虚拟线程、`sealed interface` 与 `record` 领域模型、跨并发工具与子 Agent 的可信 `RunContext` 透传、双向 VCR 与生产 JSONL `SessionReplay` 回归评估套件（`ji-eval`），以及声明式 `ji.*` Spring Boot 4 自动装配。

<details>
<summary>深入查看：运行时契约与安全边界</summary>

* **并发调度与可观测性**：`PARALLEL` 模式下非破坏性工具在虚拟线程上分段并发，破坏性工具自动形成写后读（RAW）屏障；`AgentResponse.Metrics` 零依赖统计首字延迟、模型/工具耗时、`cacheHitRate()` 与无损 `usageBreakdown`。
* **持久化恢复契约**：单一控制条目 `SessionEntry.Checkpoint` 驱动 `IDLE / SUSPENDED / INTERRUPTED` 三态恢复，O(1) 尾行 CAS `SessionStore.appendIfLeaf(...)`，尽力保留有效前缀，工具恢复语义显式为 at-least-once（详见 [docs/v0.4-design.md](docs/v0.4-design.md)）。
* **默认安全不降级**：强制 `HttpClient.Redirect.NEVER`、统一凭据脱敏 `SecretRedactor`、防 ReDoS `BoundedRegex`、`Workspace` 默认路径受限 `READ_ONLY`（`bash` 需显式开启并支持插拔 `CommandRunner` + `SandboxPolicy`）、MCP 远端工具注解默认 `UNTRUSTED`（详见 [docs/security-model.md](docs/security-model.md)）。

</details>

---

## 快速引入

需要 **Java 21+**（如使用 `ji-spring-boot-starter` 需 Spring Boot 4.x）。

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

<details>
<summary>完整 BOM 与可选模块（Workspace、MCP、ACP、Eval、Spring Boot 4）</summary>

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.5.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- 可选：工作区文件/bash 工具、SkillSources 与 JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- 可选：沙箱代码模式工具调用（GraalJS Community + 虚拟线程并发） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-codemode</artifactId>
  </dependency>

  <!-- 可选：独立 MCP 客户端（Session + Stateless 2026-07-28） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- 可选：ACP v1 服务端，直连 JetBrains IDE 与 Zed -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- 可选：VCR 录制回放、Grader 与并发 Eval 评估套件 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-eval</artifactId>
    <scope>test</scope>
  </dependency>

  <!-- 可选：Spring Boot 4 自动装配 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

</details>

### 模块矩阵

| 模块 | Artifact | 职责 |
|---|---|---|
| **Core** | `ji-agent-core` | 纯核心运行时（仅依赖 Jackson 3）：多模型协议、执行循环、会话与检查点、中间件、`ToolSearch`、`Skills`、异步 `Subagents` |
| **Workspace** | `ji-agent` | 路径受限文件工具、可插拔 `CommandRunner` + `SandboxPolicy`、`SkillSources`、`JsonlSessionStore` |
| **Code Mode** | `ji-codemode` | 沙箱化 ES2024 代码模式工具调用（`CodeMode`、`CodeSandbox`），支持并发 `Promise.all` 与 TS 声明渲染 |
| **MCP** | `ji-mcp` | 独立 MCP 客户端（`Session` + `Stateless`），远端工具注解默认 `UNTRUSTED` |
| **ACP** | `ji-acp` | 零额外依赖 ACP v1 JSON-RPC 服务端，将任意 `Agent` 接入 JetBrains IDE 与 Zed |
| **Eval** | `ji-eval` | `MockChatModel`、双向 VCR JSONL 录制回放、`Grader` 与虚拟线程并发 `Eval` 套件 |
| **Spring Boot 4** | `ji-spring-boot-starter` | 声明式 `ji.*` 自动装配、代理安全 `@Tool` 扫描、Fat JAR `Skills`、Micrometer 观测 |

---

## 常见用法

### 1. 接入 DeepSeek / OpenRouter 兼容厂商、重试与降级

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

### 2. 工作区、持久化会话、前缀 `fork()` 与无损压缩

```java
Workspace ws = Workspace.of(Path.of(".")).readOnly();

Agent agent = Agent.builder(resilient)
        .plugin(ws)                                 // 路径受限文件工具 + AGENTS.md + .agents/skills
        .interceptor(Compactor.of(fastModel))       // 无损上下文压缩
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

### 3. Spring Boot 4 声明式配置

```yaml
ji:
  models:
    reasoner:
      provider: deepseek
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro
      reasoning: true
      max-retries: 2
      primary: true
    claude:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
      model: claude-sonnet-5-5
  agent:
    system-prompt: "You are Ji."
    executor-mode: auto
  skills:
    locations:
      - classpath*:skills/
  workspace:
    path: ./workspace
    tools: read-only
  session:
    dir: ./sessions
```

---

## 文档与验证

* **[完整接入文档 (简体中文)](docs/integration-guide.zh-CN.md)** · **[Integration Guide (English)](docs/integration-guide.md)**
* **[持久化恢复设计](docs/v0.4-design.md)** · **[安全模型](docs/security-model.md)**
* **[可运行示例](examples/src/main/java/io/github/bubbletea007/ji/examples)**：`MinimalAgentExample`、`CompatibleProviderExample`、`AcpStdioExample`、`FullStackCodingAgentExample`、`CodeModeEvalBenchmarkExample`

```bash
./mvnw clean verify
```

---

## 开源协议与致谢

基于 [MIT License](LICENSE) 开源，详见 [NOTICE](NOTICE)。  
核心运行时理念灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)，并基于 Java 21 与 Spring Boot 4 从零原生重构。
