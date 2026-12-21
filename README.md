<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="108" height="108">
</picture>

# ji-agent

### The 1-dependency Java 21 AI Agent runtime.

Durable sessions · Human-in-the-loop approvals · Agent Skills (`SKILL.md`) · MCP · JetBrains & Zed ACP

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <a href="https://javadoc.io/doc/io.github.bubbletea007/ji-agent-core"><img alt="Javadoc" src="https://javadoc.io/badge2/io.github.bubbletea007/ji-agent-core/javadoc.svg"></a>
  <img alt="Java 21+" src="https://img.shields.io/badge/Java-21%2B-1f2328">
  <img alt="Core Dependencies: 1" src="https://img.shields.io/badge/Core%20Deps-1%20(Jackson%203)-1f2328">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <strong>English</strong> &nbsp;·&nbsp;
  <a href="README.zh-CN.md">简体中文</a> &nbsp;·&nbsp;
  <a href="docs/getting-started/quickstart-java.md">5-Min Quickstart</a> &nbsp;·&nbsp;
  <a href="docs/README.md">Documentation</a> &nbsp;·&nbsp;
  <a href="examples/README.md">Runnable Examples</a>
</p>

</div>

---

## Why `ji-agent`?

```text
$ ./mvnw dependency:tree -pl ji-agent-core -Dscope=runtime
io.github.bubbletea007:ji-agent-core:jar:0.5.0
\- tools.jackson.core:jackson-databind:jar:3.3.1:compile
   +- com.fasterxml.jackson.core:jackson-annotations:jar:2.23:compile
   \- tools.jackson.core:jackson-core:jar:3.3.1:compile
```

> **Zero vendor AI SDKs. Zero OkHttp. Zero Kotlin. Zero Reactor. Zero SLF4J.**  
> Built directly on JDK 21 `HttpClient` HTTP/2 SSE and Virtual Threads, with strict module boundaries enforced on every build by ArchUnit. Because Jackson 3 lives under `tools.jackson.*`, `ji-agent-core` coexists cleanly alongside Jackson 2 (`com.fasterxml.jackson.*`) in existing **Spring Boot 3.x**, **Spring Boot 4.x**, Quarkus, or plain Java services.

---

## 60-Second Quickstart

### 1. Add `ji-agent-core`

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

### 2. Run Your First Agent (100% Standalone File)

Set `OPENAI_API_KEY` (or swap `Models.openai(...)` for `Models.anthropic("claude-sonnet-5-5")`, `Models.gemini("gemini-4-neon")`, or `Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")` — or run offline with zero API keys via [`QuickstartOfflineExample`](examples/README.md)):

```java
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

public final class QuickStart {
    record OrderQuery(@Description("Order ID, e.g. ORD-42") String orderId) {}

    public static void main(String[] args) {
        AgentTool<OrderQuery> lookupOrder = AgentTool.of(
                        "lookup_order",
                        "Look up payment status for an order",
                        OrderQuery.class,
                        (in, ctx) -> ToolResult.text("Order " + in.orderId() + ": charged twice ($49.00 x 2)."))
                .readOnly();

        ChatModel model = Models.openai("gpt-6.2-sol").build();
        Agent agent = Agent.builder(model)
                .systemPrompt("You are a concise billing support assistant.")
                .tool(lookupOrder)
                .build();

        AgentResponse res = agent.stream("Check ORD-42 and tell me if a refund is needed.")
                .onText(System.out::print)
                .complete();
        System.out.printf("%n[turns=%d, tokens=%d]%n", res.turns(), res.usage().totalTokens());
    }
}
```

<details>
<summary>Prefer declarative <code>@Tool</code> methods or Spring Boot auto-configuration?</summary>

**Declarative `@Tool` POJO / Spring Service** (enable `<parameters>true</parameters>` in `maven-compiler-plugin`; Spring Boot enables this automatically):

```java
public final class OrderTools {
    @Tool(value = "Look up payment status for an order", readOnly = true)
    public String lookupOrder(@Description("Order ID") String orderId, RunContext runCtx) {
        String tenant = runCtx.get(TENANT_ID);
        return "Order " + orderId + " for tenant " + (tenant != null ? tenant : "default");
    }
}

Agent agent = Agent.builder(model).toolsFrom(new OrderTools()).build();
```

**Spring Boot 4 (`ji-spring-boot-starter`)**: configure `ji.models.*` in `application.yml` and inject `Agent` or `SessionManager` directly into your `@RestController`. Using **Spring Boot 3.x**? Wire `ji-agent-core` in 15 lines of `@Bean` config with zero Jackson classpath conflicts — see **[Spring Boot 3.x & Manual Wiring](docs/getting-started/spring-boot-3-and-others.md)**.

</details>

---

## Where Should I Start?

| Your Goal | Read This Next |
|---|---|
| **Run a pure Java 21 agent** (offline mock or live LLM + `@Tool`) | [Pure Java 21 Quickstart](docs/getting-started/quickstart-java.md) |
| **Build a Spring Boot 4 SSE streaming chat API** | [Spring Boot 4 Web Quickstart](docs/getting-started/quickstart-spring-boot.md) |
| **Integrate into an existing Spring Boot 3.x / Quarkus app** | [Spring Boot 3.x & Manual Wiring](docs/getting-started/spring-boot-3-and-others.md) |
| **Understand `Agent` vs `AgentSession` vs `SessionManager` vs `RunContext`** | [Sessions & Trusted Context](docs/concepts/sessions-and-context.md) |
| **Persist sessions in PostgreSQL / MySQL / Redis** | [Custom Database / Redis `SessionStore`](docs/guides/custom-session-store.md) |
| **Add human-in-the-loop approval across pods & restarts** | [Human-in-the-Loop Approvals](docs/guides/human-in-the-loop.md) |
| **Connect DeepSeek, Qwen, Ollama, vLLM, or corporate mTLS gateways** | [Model Providers & Routing](docs/guides/model-providers.md) |
| **Choose between `@Tool`, `ToolSearch`, `Skills`, `CodeMode`, or `Subagents`** | [Tools & Discovery](docs/concepts/tools-and-discovery.md) · [Multi-Agent Patterns](docs/concepts/multi-agent-patterns.md) |
| **Turn production JSONL incidents into deterministic CI tests** | [Testing, VCR & CI Evaluation](docs/guides/testing-and-eval.md) |

👉 Full documentation hub: **[docs/README.md](docs/README.md)** · AI Coding Assistant index: **[llms.txt](llms.txt)** & **[Integration `SKILL.md`](docs/skill/ji-agent/SKILL.md)**

---

## Architecture & Module Matrix

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent Runtime Architecture" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

Import `ji-bom` to manage versions across all modules, and pull in only what your service needs:

| Module | Artifact | Runtime Dependencies | When You Need It |
|---|---|---|---|
| **Core** | `ji-agent-core` | Jackson 3 only | Always: LLM providers, `Agent`, `AgentSession`, `Approval`, `Interceptors`, `Compactor`, `ToolSearch`, async `Subagents` |
| **Workspace** | `ji-workspace` | `ji-agent-core` | Confined local file tools (`read`/`write`/`edit`/`grep`), pluggable `CommandRunner` + `SandboxPolicy`, `AGENTS.md` discovery |
| **JSONL Sessions** | `ji-session-jsonl` | `ji-agent-core` | Crash-healing local `JsonlSessionStore` with cross-process locking & optional `fsync` |
| **Agent Skills** | `ji-skills` | `ji-agent-core` + `snakeyaml-engine` 3.0+ | `agentskills.io` `SKILL.md` progressive disclosure (`Skills`, `SkillSources`, BM25 `search_skills`) |
| **All-in-One Bundle** | `ji-agent` | Zero-source umbrella | Convenience bundle pulling `ji-agent-core` + `ji-workspace` + `ji-session-jsonl` + `ji-skills` |
| **Code Mode** | `ji-codemode` | `ji-agent-core` + GraalJS 25.6+ | Sandboxed ES2024 script orchestration (`Promise.all` batching without bloating LLM context) |
| **MCP** | `ji-mcp` | `ji-agent-core` + MCP SDK 2.2+ | Connecting external MCP tool servers (`Stdio` / `Streamable HTTP`, `Session` + `Stateless`) |
| **ACP** | `ji-acp` | `ji-agent-core` | Exposing your Java `Agent` to JetBrains IDEs & Zed over ACP v1 stdio |
| **Eval** | `ji-eval` | `ji-agent-core` | `MockChatModel`, VCR cassette replay, production `SessionReplay`, and CI `Eval` + `Grader` suites |
| **Spring Boot 4** | `ji-spring-boot-starter` | `ji-agent-core` + Spring Boot 4.2+ | Declarative `ji.*` YAML auto-configuration, proxy-safe `@Tool` scanning, Fat-JAR `Skills`, Micrometer observations |

<details>
<summary>Maven BOM snippet (<code>ji-bom</code>)</summary>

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

## Try Runnable Examples Locally

```bash
# Run the offline zero-API-key quickstart & CodeMode benchmark immediately:
./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample
./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample

# Run full test suite + 14 ArchUnit architecture rules + Spotless check:
./mvnw clean verify
```

---

## Contributing, Security & License

* **Contributing**: See [CONTRIBUTING.md](CONTRIBUTING.md) and architecture invariants in [AGENTS.md](AGENTS.md).
* **Security**: See [SECURITY.md](SECURITY.md) and the [Workspace & Sandbox Threat Model](docs/reference/security-model.md).
* **License**: [MIT License](LICENSE) — see [NOTICE](NOTICE). Core runtime philosophy inspired by [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi), re-engineered from first principles in idiomatic Java 21.
