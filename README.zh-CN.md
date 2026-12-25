<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="84" height="84">
</picture>

# ji-agent

**Java 21 应有的 AI Agent 运行时。** 单依赖、零冲突、面向生产。

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <a href="https://javadoc.io/doc/io.github.bubbletea007/ji-agent-core"><img alt="Javadoc" src="https://javadoc.io/badge2/io.github.bubbletea007/ji-agent-core/javadoc.svg"></a>
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <a href="README.md">English</a> &nbsp;·&nbsp;
  <strong>简体中文</strong> &nbsp;·&nbsp;
  <a href="docs/getting-started/quickstart-java.zh-CN.md">快速上手</a> &nbsp;·&nbsp;
  <a href="docs/README.zh-CN.md">文档</a> &nbsp;·&nbsp;
  <a href="examples/README.md">示例</a> &nbsp;·&nbsp;
  <a href="llms.txt">llms.txt</a>
</p>

</div>

<br/>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/highlights-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/highlights-light.svg">
    <img alt="ji-agent 依赖体量与 CodeMode 上下文基准对比" src="docs/highlights-light.svg" width="100%">
  </picture>
</p>

直接基于 JDK 21 `HttpClient`（HTTP/2 SSE）与虚拟线程构建。运行时仅依赖 Jackson 3（`tools.jackson.*`），可与 Spring Boot 3.x、Spring Boot 4.x、Quarkus 或纯 Java 服务中的 Jackson 2 零冲突共存，主流模型一行切换。

## 快速开始

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.6.1</version>
</dependency>
```

```java
record ReviewVerdict(boolean approved, List<String> risks) {}

Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build()) // 也可换为 claude-sonnet-5-5 / gemini-4-neon / deepseek-v4-pro / qwen3.8-max
        .systemPrompt("Review code and SQL changes carefully.")
        .toolsFrom(new RepoTools())
        .build();

agent.stream("排查结账接口延迟飙升的原因。")
        .context(TENANT_ID, currentTenantId) // 跨虚拟线程透传，永不暴露给 LLM
        .onText(System.out::print)
        .complete();

ReviewVerdict verdict = agent.run("审查这段迁移 SQL...", ReviewVerdict.class).value();
```

<details>
<summary>声明式 <code>@Tool</code>、Spring Boot 3.x / 4.x 与零 Key 本地运行</summary>

**声明式 `@Tool`**（编译需开启 `-parameters`，Spring Boot 默认已开启）：

```java
public final class RepoTools {
    @Tool(value = "查询当前租户最近的故障事件", readOnly = true)
    public String recentIncidents(@Description("服务名") String service, RunContext ctx) {
        return incidents.find(Objects.requireNonNull(ctx.get(TENANT_ID)), service);
    }
}
```

- **Spring Boot 4.2+**：引入 `ji-spring-boot-starter`，配置 `ji.models.*` 后直接注入 `Agent` / `SessionManager`。
- **Spring Boot 3.x / Quarkus**：直接引入 `ji-agent-core` — [手动 `@Bean` 装配指南](docs/getting-started/spring-boot-3-and-others.zh-CN.md)。
- **无需 API Key 本地体验**：
  ```bash
  ./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample
  ./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample
  ```

</details>

## 用它构建什么

**持久化人机审批工作流** — 高危操作前挂起并落盘至 PostgreSQL / MySQL / Redis，立即释放线程；数小时后可在任意 Pod 原子恢复。

```java
Agent agent = Agent.builder(model)
        .toolsFrom(billingTools)
        .interceptor(Approval.durable().forDestructive().build())
        .build();

AgentResponse r1 = session.run("把订单 ORD-42 多扣的 49 元退掉。"); // Pod A：挂起，0 线程占用
AgentResponse r2 = session.resume(AgentSession.ResumeInput.approve(toolCallId)).complete(); // Pod B
```

**百级工具与长对话上下文管道** — 在工具膨胀和超长会话场景下，保持 Prompt 精简与前缀 KV-Cache 稳定。

```java
Agent agent = Agent.builder(primaryModel)
        .plugin(ToolSearch.of(hundredsOfTools))                              // BM25 按需延迟发现
        .plugin(Skills.builder().source(skillSource).build())                // agentskills.io SKILL.md
        .plugin(CodeMode.builder().tools(readTools).sandbox(sandbox).build()) // GraalJS Promise.all
        .interceptor(Compactor.of(fastModel).withContextWindow(128_000))     // 真实 Usage 校准两阶段压缩
        .build();
```

**可回归评测且原生接入 IDE 的 Agent** — 将线上 JSONL 日志转为确定性 CI 门禁，接入双协议 MCP（`SESSION` + `STATELESS`），或经 ACP v1 直连 JetBrains IDE 与 Zed。

```java
SessionReplay.Slice slice = SessionReplay.fromPath(Path.of("incidents/prod-42.jsonl")).sliceLastTurn();
Eval.suite("regression")
        .target(agent.toBuilder().systemPrompt(newPrompt).interceptor(slice.toolInterceptor()).build())
        .addCase(slice.toCase("prod-42", Grader.calledTool("lookupOrder"), Grader.noToolErrors()))
        .run()
        .assertPassRate(0.95);
```

## 架构与模块

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent 运行时架构图" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

围绕 `ji-agent-core` 的 8 个纯星型实现模块 + 1 个零源码聚合包 `ji-agent`。大多数后端服务只需引入 `ji-agent-core`。

| 模块 | Artifact | 额外运行时依赖 | 用途 |
|---|---|---|---|
| **Core** | `ji-agent-core` | 仅 Jackson 3 | 模型协议、`Agent`、`AgentSession`、`RunContext`、`Approval`、`Compactor`、`ToolSearch`、`Subagents` |
| **Workspace** | `ji-workspace` | — | 受限文件工具、`CommandRunner`/`SandboxPolicy`、`AGENTS.md`、`JsonlSessionStore` |
| **Skills** | `ji-skills` | `snakeyaml-engine` 3.0+ | `agentskills.io` `SKILL.md` 发现与 BM25 `search_skills` |
| **聚合包** | `ji-agent` | 零源码聚合 | 聚合 `ji-agent-core` + `ji-workspace` + `ji-skills` |
| **Code Mode** | `ji-codemode` | GraalJS 25.6+ | 沙箱 ES2024 脚本编排（`Promise.all`） |
| **MCP** | `ji-mcp` | MCP SDK 2.2+ | MCP 客户端（`Stdio` / `Streamable HTTP`，`SESSION` + `STATELESS`） |
| **ACP** | `ji-acp` | — | 面向 JetBrains IDE 与 Zed 的 ACP v1 stdio 服务端 |
| **Eval** | `ji-eval` | — | `MockChatModel`、`Vcr`、`SessionReplay`、`Eval`、`Grader` |
| **Spring Boot 4** | `ji-spring-boot-starter` | Spring Boot 4.2+ | `ji.*` 自动装配、AOP 安全 `@Tool` 扫描、Fat-JAR `Skills` |

<details>
<summary>Maven BOM（<code>ji-bom:0.6.1</code>）</summary>

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.6.1</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

</details>

## 文档导航

- **入门**: [Java 21](docs/getting-started/quickstart-java.zh-CN.md) · [Spring Boot 4](docs/getting-started/quickstart-spring-boot.zh-CN.md) · [Spring Boot 3.x](docs/getting-started/spring-boot-3-and-others.zh-CN.md)
- **概念**: [架构与生命周期](docs/concepts/architecture-and-modules.zh-CN.md) · [会话与 `RunContext`](docs/concepts/sessions-and-context.zh-CN.md) · [工具与发现](docs/concepts/tools-and-discovery.zh-CN.md) · [多 Agent](docs/concepts/multi-agent-patterns.zh-CN.md)
- **指南**: [模型与容错](docs/guides/model-providers.zh-CN.md) · [自定义 `SessionStore`](docs/guides/custom-session-store.zh-CN.md) · [人机审批](docs/guides/human-in-the-loop.zh-CN.md) · [护栏与压缩](docs/guides/guardrails-and-compaction.zh-CN.md) · [Workspace / MCP / ACP](docs/guides/workspace-mcp-acp.zh-CN.md) · [测试与 Eval](docs/guides/testing-and-eval.zh-CN.md) · [上线清单](docs/guides/production-checklist.zh-CN.md)
- **参考**: [Spring 配置](docs/reference/spring-properties.zh-CN.md) · [异常与事件](docs/reference/exceptions-and-events.zh-CN.md) · [安全模型](docs/reference/security-model.zh-CN.md) · [示例](examples/README.md) · [`llms.txt`](llms.txt) · [`SKILL.md`](docs/skill/ji-agent/SKILL.md)

---

运行 `./mvnw clean verify` 执行全部测试、15 条 ArchUnit 规则与 Spotless 检查。

[CONTRIBUTING.md](CONTRIBUTING.md) · [AGENTS.md](AGENTS.md) · [SECURITY.md](SECURITY.md) · [MIT License](LICENSE)（[NOTICE](NOTICE)）— 灵感源自 [pi](https://github.com/earendil-works/pi)。
