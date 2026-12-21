<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="108" height="108">
</picture>

# ji-agent

### 仅 1 个核心依赖的 Java 21 AI Agent 运行时

持久化会话与断点续跑 · 人机审批挂起恢复 · Agent Skills（`SKILL.md`）· MCP · JetBrains & Zed ACP

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <a href="https://javadoc.io/doc/io.github.bubbletea007/ji-agent-core"><img alt="Javadoc" src="https://javadoc.io/badge2/io.github.bubbletea007/ji-agent-core/javadoc.svg"></a>
  <img alt="Java 21+" src="https://img.shields.io/badge/Java-21%2B-1f2328">
  <img alt="核心依赖: 1" src="https://img.shields.io/badge/Core%20Deps-1%20(Jackson%203)-1f2328">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <a href="README.md">English</a> &nbsp;·&nbsp;
  <strong>简体中文</strong> &nbsp;·&nbsp;
  <a href="docs/getting-started/quickstart-java.zh-CN.md">5 分钟快速上手</a> &nbsp;·&nbsp;
  <a href="docs/README.zh-CN.md">完整文档导航</a> &nbsp;·&nbsp;
  <a href="examples/README.md">可运行示例</a>
</p>

</div>

---

## 为什么选择 `ji-agent`？

```text
$ ./mvnw dependency:tree -pl ji-agent-core -Dscope=runtime
io.github.bubbletea007:ji-agent-core:jar:0.5.0
\- tools.jackson.core:jackson-databind:jar:3.3.1:compile
   +- com.fasterxml.jackson.core:jackson-annotations:jar:2.23:compile
   \- tools.jackson.core:jackson-core:jar:3.3.1:compile
```

> **零厂商 AI SDK · 零 OkHttp · 零 Kotlin · 零 Reactor · 零 SLF4J。**  
> 直接基于 JDK 21 原生 `HttpClient` HTTP/2 SSE 与虚拟线程构建，由 ArchUnit 在每次构建中强制守护架构边界。由于 Jackson 3 使用独立包名 `tools.jackson.*`，`ji-agent-core` 可与存量系统的 Jackson 2（`com.fasterxml.jackson.*`）同进程零冲突共存，无缝接入 **Spring Boot 3.x**、**Spring Boot 4.x**、Quarkus 或任意纯 Java 服务。

---

## 60 秒快速体验

### 1. 引入单个核心依赖

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

### 2. 运行你的第一个 Agent（单文件 100% 可直接编译运行）

配置环境变量 `OPENAI_API_KEY`（国内环境可一行替换为 `Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro").apiKey(...)` 或百炼 `qwen3.8-max`，也可直接运行零 API Key 离线示例 [`QuickstartOfflineExample`](examples/README.md)）：

```java
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

public final class QuickStart {
    record OrderQuery(@Description("订单号，例如 ORD-42") String orderId) {}

    public static void main(String[] args) {
        AgentTool<OrderQuery> lookupOrder = AgentTool.of(
                        "lookup_order",
                        "查询指定订单的扣款状态",
                        OrderQuery.class,
                        (in, ctx) -> ToolResult.text("订单 " + in.orderId() + "：存在重复扣款（¥49.00 x 2）。"))
                .readOnly();

        ChatModel model = Models.openai("gpt-6.2-sol").build();
        Agent agent = Agent.builder(model)
                .systemPrompt("你是一个简洁准确的订单客服助手。")
                .tool(lookupOrder)
                .build();

        AgentResponse res = agent.stream("帮我查一下订单 ORD-42 是否需要退款。")
                .onText(System.out::print)
                .complete();
        System.out.printf("%n[轮次=%d, 总Token=%d]%n", res.turns(), res.usage().totalTokens());
    }
}
```

<details>
<summary>更喜欢声明式 <code>@Tool</code> 注解或 Spring Boot 自动装配？点此展开</summary>

**声明式 `@Tool` 方法绑定**（普通 Maven 项目需在 `maven-compiler-plugin` 开启 `<parameters>true</parameters>`；Spring Boot 项目已默认开启）：

```java
public final class OrderTools {
    @Tool(value = "查询指定订单的扣款状态", readOnly = true)
    public String lookupOrder(@Description("订单号") String orderId, RunContext runCtx) {
        String tenant = runCtx.get(TENANT_ID);
        return "租户 " + (tenant != null ? tenant : "default") + " 的订单 " + orderId;
    }
}

Agent agent = Agent.builder(model).toolsFrom(new OrderTools()).build();
```

**Spring Boot 4 自动装配（`ji-spring-boot-starter`）**：在 `application.yml` 配置 `ji.models.*`，即可在 `@RestController` 中直接注入 `Agent` 或 `SessionManager`。  
**公司还在用 Spring Boot 3.x？** 直接引 `ji-agent-core`，15 行 `@Bean` 配置即可零冲突接入 —— 详见 **[Spring Boot 3.x 与手动装配指南](docs/getting-started/spring-boot-3-and-others.zh-CN.md)**。

</details>

---

## 新人接入导航：我该看哪篇？

| 我想解决什么问题 | 推荐直达文档 |
|---|---|
| **纯 Java 21 从零跑通**（含零 Key 离线体验、`@Tool` 编译配置） | [纯 Java 21 5 分钟上手](docs/getting-started/quickstart-java.zh-CN.md) |
| **在 Spring Boot 4 写一个 SSE 流式对话 Web 接口** | [Spring Boot 4 Web 快速上手](docs/getting-started/quickstart-spring-boot.zh-CN.md) |
| **接入存量 Spring Boot 3.x / Quarkus / 普通服务** | [Spring Boot 3.x 与手动 `@Bean` 接入](docs/getting-started/spring-boot-3-and-others.zh-CN.md) |
| **搞懂 `Agent`、`AgentSession`、`SessionManager` 与 `RunContext` 怎么选** | [会话生命周期与可信上下文](docs/concepts/sessions-and-context.zh-CN.md) |
| **把多轮对话存进 MySQL / PostgreSQL / Redis（不落本地文件）** | [自定义数据库 / Redis `SessionStore`](docs/guides/custom-session-store.zh-CN.md) |
| **实现前端点“批准/拒绝”的跨实例人工审批接口** | [人机协同审批（实时 vs 跨重启持久化）](docs/guides/human-in-the-loop.zh-CN.md) |
| **接入 DeepSeek、通义千问（百炼）、智谱、Ollama 或内网网关** | [模型厂商接入与容错路由速查](docs/guides/model-providers.zh-CN.md) |
| **在 `@Tool`、`ToolSearch`、`Skills`、`CodeMode`、`Subagents` 间选型** | [工具与渐进式发现](docs/concepts/tools-and-discovery.zh-CN.md) · [多 Agent 协作模式](docs/concepts/multi-agent-patterns.zh-CN.md) |
| **把线上翻车的会话 5 行代码变成确定性 CI 回归测试** | [单元测试、VCR 回放与 CI 评估](docs/guides/testing-and-eval.zh-CN.md) |

👉 完整文档中心：**[docs/README.zh-CN.md](docs/README.zh-CN.md)** · AI 编程助手快速接入索引：**[llms.txt](llms.txt)** 与 **[官方接入 `SKILL.md`](docs/skill/ji-agent/SKILL.md)**

---

## 架构一览与按需模块矩阵

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent 运行时架构图" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

推荐通过 `ji-bom` 统一管理版本，按业务实际需要引入最小模块组合：

| 模块 | Artifact | 运行时依赖 | 什么时候需要引入 |
|---|---|---|---|
| **Core** | `ji-agent-core` | 仅 Jackson 3 | **必选**：多模型协议、`Agent`、`AgentSession`、`Approval`、`Interceptors`、`Compactor`、`ToolSearch`、异步 `Subagents` |
| **Workspace** | `ji-workspace` | `ji-agent-core` | 本地受限文件工具（`read`/`write`/`edit`/`grep`）、`CommandRunner` + `SandboxPolicy`、`AGENTS.md` 自动加载 |
| **JSONL 会话存储** | `ji-session-jsonl` | `ji-agent-core` | 带崩溃尾行自愈与跨进程锁的本地 `JsonlSessionStore` |
| **Agent Skills** | `ji-skills` | `ji-agent-core` + `snakeyaml-engine` 3.0+ | `agentskills.io` `SKILL.md` 三层渐进式披露（`Skills`、`SkillSources`、BM25 `search_skills`） |
| **全家桶聚合包** | `ji-agent` | 零源码聚合 | 一键聚合 `ji-agent-core` + `ji-workspace` + `ji-session-jsonl` + `ji-skills` |
| **Code Mode** | `ji-codemode` | `ji-agent-core` + GraalJS 25.6+ | 需要沙箱 ES2024 脚本编排工具（`Promise.all` 并发过滤，中间数据不挤占 LLM 上下文） |
| **MCP** | `ji-mcp` | `ji-agent-core` + MCP SDK 2.2+ | 需要连接外部 MCP Server（支持 `Stdio` / `Streamable HTTP`，`Session` + `Stateless`） |
| **ACP** | `ji-acp` | `ji-agent-core` | 需要将你的 Java `Agent` 通过 ACP v1 接入 JetBrains IDE 或 Zed |
| **Eval** | `ji-eval` | `ji-agent-core` | 单元测试 `MockChatModel`、VCR 录制回放、线上日志 `SessionReplay` 与 `Eval` 评测门禁 |
| **Spring Boot 4** | `ji-spring-boot-starter` | `ji-agent-core` + Spring Boot 4.2+ | Spring Boot 4 声明式 `ji.*` 自动装配、代理安全 `@Tool` 扫描、Fat-JAR `Skills`、Micrometer 观测 |

<details>
<summary>Maven BOM 版本管理片段（<code>ji-bom</code>）</summary>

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
```

</details>

---

## 本地一键运行示例

```bash
# 无需任何 API Key，30 秒本地体验完整 Agent 循环与 CodeMode 基准评测：
./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample
./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample

# 运行全量单测 + 14 条 ArchUnit 架构守卫 + Spotless 格式检查：
./mvnw clean verify
```

---

## 参与贡献、安全与开源协议

* **贡献指南**：见 [CONTRIBUTING.md](CONTRIBUTING.md) 与内核架构约束 [AGENTS.md](AGENTS.md)。
* **安全边界**：见 [SECURITY.md](SECURITY.md) 与 [内置工具安全威胁模型](docs/reference/security-model.zh-CN.md)。
* **开源协议**：基于 [MIT License](LICENSE) 开源，详见 [NOTICE](NOTICE)。核心运行时理念灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)，基于 Java 21 从零原生重构。
