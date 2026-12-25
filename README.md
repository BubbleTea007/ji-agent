<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="84" height="84">
</picture>

# ji-agent

**How Java 21 does AI Agents.** One dependency, zero Jar Hell, built for production.

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <a href="https://javadoc.io/doc/io.github.bubbletea007/ji-agent-core"><img alt="Javadoc" src="https://javadoc.io/badge2/io.github.bubbletea007/ji-agent-core/javadoc.svg"></a>
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <strong>English</strong> &nbsp;·&nbsp;
  <a href="README.zh-CN.md">简体中文</a> &nbsp;·&nbsp;
  <a href="docs/getting-started/quickstart-java.md">Quickstart</a> &nbsp;·&nbsp;
  <a href="docs/README.md">Docs</a> &nbsp;·&nbsp;
  <a href="examples/README.md">Examples</a> &nbsp;·&nbsp;
  <a href="llms.txt">llms.txt</a>
</p>

</div>

<br/>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/highlights-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/highlights-light.svg">
    <img alt="ji-agent dependency footprint and CodeMode context benchmark" src="docs/highlights-light.svg" width="100%">
  </picture>
</p>

Built directly on JDK 21 `HttpClient` (HTTP/2 SSE) and Virtual Threads. Jackson 3 (`tools.jackson.*`) is the only core runtime dependency, so `ji-agent` runs cleanly alongside Jackson 2 in Spring Boot 3.x, Spring Boot 4.x, Quarkus, or plain Java — every model a single swap away.

## Quick Start

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.6.1</version>
</dependency>
```

```java
record ReviewVerdict(boolean approved, List<String> risks) {}

Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build()) // or claude-sonnet-5-5 / gemini-4-neon / deepseek-v4-pro
        .systemPrompt("Review code and SQL changes carefully.")
        .toolsFrom(new RepoTools())
        .build();

agent.stream("Explain why checkout latency spiked.")
        .context(TENANT_ID, currentTenantId) // Virtual-Thread safe, never exposed to the LLM
        .onText(System.out::print)
        .complete();

ReviewVerdict verdict = agent.run("Audit this migration SQL...", ReviewVerdict.class).value();
```

<details>
<summary>Declarative <code>@Tool</code>, Spring Boot 3.x / 4.x, and zero-API-key examples</summary>

**Declarative `@Tool`** (compile with `-parameters`; automatic in Spring Boot):

```java
public final class RepoTools {
    @Tool(value = "Look up recent incidents for the current tenant", readOnly = true)
    public String recentIncidents(@Description("Service name") String service, RunContext ctx) {
        return incidents.find(Objects.requireNonNull(ctx.get(TENANT_ID)), service);
    }
}
```

- **Spring Boot 4.2+**: add `ji-spring-boot-starter`, configure `ji.models.*`, and inject `Agent` / `SessionManager`.
- **Spring Boot 3.x / Quarkus**: depend on `ji-agent-core` directly — [manual `@Bean` guide](docs/getting-started/spring-boot-3-and-others.md).
- **Run locally with no API key**:
  ```bash
  ./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample
  ./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample
  ```

</details>

## What You Can Build

**Durable human-in-the-loop workflows** — Pause before destructive actions, persist checkpoints to PostgreSQL / MySQL / Redis, release the thread immediately, and resume hours later on any pod.

```java
Agent agent = Agent.builder(model)
        .toolsFrom(billingTools)
        .interceptor(Approval.durable().forDestructive().build())
        .build();

AgentResponse r1 = session.run("Refund $49 on order ORD-42."); // Pod A: suspends with 0 parked threads
AgentResponse r2 = session.resume(AgentSession.ResumeInput.approve(toolCallId)).complete(); // Pod B
```

**High-scale tool & context pipelines** — Keep prompts compact and KV-cache prefixes stable across hundreds of tools and long-running sessions.

```java
Agent agent = Agent.builder(primaryModel)
        .plugin(ToolSearch.of(hundredsOfTools))                              // BM25 deferred discovery
        .plugin(Skills.builder().source(skillSource).build())                // agentskills.io SKILL.md
        .plugin(CodeMode.builder().tools(readTools).sandbox(sandbox).build()) // GraalJS Promise.all
        .interceptor(Compactor.of(fastModel).withContextWindow(128_000))     // Usage-calibrated 2-stage compaction
        .build();
```

**Regression-tested & IDE-native agents** — Turn production JSONL logs into deterministic CI gates, connect external MCP servers (`SESSION` + `STATELESS`), or plug the same `Agent` into JetBrains IDEs and Zed over ACP v1.

```java
SessionReplay.Slice slice = SessionReplay.fromPath(Path.of("incidents/prod-42.jsonl")).sliceLastTurn();
Eval.suite("regression")
        .target(agent.toBuilder().systemPrompt(newPrompt).interceptor(slice.toolInterceptor()).build())
        .addCase(slice.toCase("prod-42", Grader.calledTool("lookupOrder"), Grader.noToolErrors()))
        .run()
        .assertPassRate(0.95);
```

## Architecture & Modules

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent Runtime Architecture" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

8 implementation modules in a strict star topology around `ji-agent-core`, plus the zero-source `ji-agent` umbrella. Most backend services only need `ji-agent-core`.

| Module | Artifact | Extra Runtime Deps | Purpose |
|---|---|---|---|
| **Core** | `ji-agent-core` | Jackson 3 only | Providers, `Agent`, `AgentSession`, `RunContext`, `Approval`, `Compactor`, `ToolSearch`, `Subagents` |
| **Workspace** | `ji-workspace` | — | Confined file tools, `CommandRunner`/`SandboxPolicy`, `AGENTS.md`, `JsonlSessionStore` |
| **Skills** | `ji-skills` | `snakeyaml-engine` 3.0+ | `agentskills.io` `SKILL.md` discovery & BM25 `search_skills` |
| **Umbrella** | `ji-agent` | Zero-source bundle | Aggregates `ji-agent-core` + `ji-workspace` + `ji-skills` |
| **Code Mode** | `ji-codemode` | GraalJS 25.6+ | Sandboxed ES2024 script orchestration (`Promise.all`) |
| **MCP** | `ji-mcp` | MCP SDK 2.2+ | MCP client (`Stdio` / `Streamable HTTP`, `SESSION` + `STATELESS`) |
| **ACP** | `ji-acp` | — | ACP v1 stdio server for JetBrains IDEs & Zed |
| **Eval** | `ji-eval` | — | `MockChatModel`, `Vcr`, `SessionReplay`, `Eval`, `Grader` |
| **Spring Boot 4** | `ji-spring-boot-starter` | Spring Boot 4.2+ | `ji.*` auto-configuration, AOP-safe `@Tool` scanning, Fat-JAR `Skills` |

<details>
<summary>Maven BOM (<code>ji-bom:0.6.1</code>)</summary>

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

## Documentation

- **Start**: [Java 21](docs/getting-started/quickstart-java.md) · [Spring Boot 4](docs/getting-started/quickstart-spring-boot.md) · [Spring Boot 3.x](docs/getting-started/spring-boot-3-and-others.md)
- **Concepts**: [Architecture & Lifecycle](docs/concepts/architecture-and-modules.md) · [Sessions & `RunContext`](docs/concepts/sessions-and-context.md) · [Tools & Discovery](docs/concepts/tools-and-discovery.md) · [Multi-Agent](docs/concepts/multi-agent-patterns.md)
- **Guides**: [Providers & Failover](docs/guides/model-providers.md) · [Custom `SessionStore`](docs/guides/custom-session-store.md) · [HITL Approvals](docs/guides/human-in-the-loop.md) · [Guardrails & Compaction](docs/guides/guardrails-and-compaction.md) · [Workspace / MCP / ACP](docs/guides/workspace-mcp-acp.md) · [Testing & Eval](docs/guides/testing-and-eval.md) · [Production Checklist](docs/guides/production-checklist.md)
- **Reference**: [Spring Properties](docs/reference/spring-properties.md) · [Exceptions & Events](docs/reference/exceptions-and-events.md) · [Security Model](docs/reference/security-model.md) · [Examples](examples/README.md) · [`llms.txt`](llms.txt) · [`SKILL.md`](docs/skill/ji-agent/SKILL.md)

---

Run `./mvnw clean verify` to execute all tests, 15 ArchUnit rules, and Spotless checks.

[CONTRIBUTING.md](CONTRIBUTING.md) · [AGENTS.md](AGENTS.md) · [SECURITY.md](SECURITY.md) · [MIT License](LICENSE) ([NOTICE](NOTICE)) — inspired by [pi](https://github.com/earendil-works/pi).
