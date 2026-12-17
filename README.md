<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent" src="docs/logo.svg" width="112" height="112">
</picture>

# ji-agent

### The 1-dependency Java 21 AI Agent runtime.

Durable sessions · Human-in-the-loop approvals · Agent Skills (`SKILL.md`) · MCP · JetBrains & Zed ACP

<p>
  <a href="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core"></a>
  <img alt="Java 21+" src="https://img.shields.io/badge/Java-21%2B-1f2328">
  <img alt="Core Dependencies: 1" src="https://img.shields.io/badge/Core%20Deps-1%20(Jackson%203)-1f2328">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue.svg"></a>
</p>

<p>
  <strong>English</strong> &nbsp;·&nbsp;
  <a href="README.zh-CN.md">简体中文</a> &nbsp;·&nbsp;
  <a href="docs/integration-guide.md">Integration Guide</a> &nbsp;·&nbsp;
  <a href="examples/src/main/java/io/github/bubbletea007/ji/examples">Examples</a>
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

> Zero vendor AI SDKs. Zero OkHttp. Zero Kotlin. Zero Reactor. Zero SLF4J. Zero reflection in the core runtime — built directly on JDK 21 `HttpClient` HTTP/2 SSE and Virtual Threads, and enforced on every build by ArchUnit.

```java
Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build())
        .systemPrompt("You are a precise Java engineering assistant.")
        .toolsFrom(new OrderService())                                    // @Tool zero-boilerplate binding
        .plugin(Skills.from(SkillSources.workspace(Path.of("."))))        // .agents/skills progressive disclosure
        .interceptor(Approval.durable().forDestructive().build())         // suspend & resume across restarts
        .build();

agent.stream("Audit order #42 and refund if duplicated.")
        .onText(System.out::print)
        .complete();
```

---

## Architecture at a Glance

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/architecture-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/architecture-light.svg">
    <img alt="ji-agent Runtime Architecture" src="docs/architecture-light.svg" width="100%">
  </picture>
</p>

### Design Principles

* **Single-dependency core, ArchUnit-enforced** — Four cycle-free packages (`ji.ai → ji.core → {ji.session, ji.middleware}`), zero split packages across seven modules, zero third-party types in public APIs, and zero file or process I/O in core.
* **KV-cache-first, Code Mode & progressive discovery** — Canonical sorted JSON serialization and prompt prefix caching out of the box; `ToolSearch`, `agentskills.io` `Skills` (`SKILL.md` + BM25 `search_skills`), sandboxed `ji-codemode` (`Promise.all` tool orchestration), and async Virtual-Thread `Subagents` keep large workflows compact and fast.
* **Durable sessions & human-in-the-loop approvals** — Linear append-only JSONL journals with crash-tail self-healing, prefix `fork()`, non-destructive CJK-aware `Compactor`, and `Approval.durable()` suspend/resume across process restarts.
* **4-stage composable middleware** — Symmetric `Run → Turn → Model → Tool` around-interception (`AgentInterceptor`) with built-in guardrails (`parallelGuard`, `loopGuard`, `softLanding`, `verifyBeforeFinish`, `offloadToolOutput`, `cacheReadOnlyTools`, `escalateModel`).
* **Full protocol & IDE reach** — Native OpenAI (Responses & Chat), Anthropic, Gemini, OpenAI-compatible vendors (DeepSeek / OpenRouter) with images & PDF documents (`Content.image`/`pdf`/`document`), standalone MCP (`Session` + `Stateless`), and zero-dependency ACP v1 for JetBrains IDEs & Zed.
* **Built for Java 21 & Spring Boot 4** — Virtual Threads, `sealed interface` and `record` domain models, `RunContext` trusted context propagation across parallel tools & subagents, deterministic VCR & production JSONL `SessionReplay` CI evaluation (`ji-eval`), and declarative `ji.*` Spring Boot 4 auto-configuration.

<details>
<summary>Deep dive: runtime guarantees &amp; ArchUnit boundaries</summary>

* **Execution & scheduling**: `PARALLEL` tool batches execute read-only/non-destructive tools concurrently on Virtual Threads while destructive tools establish read-after-write barriers; `AgentResponse.Metrics` tracks `firstTokenMs`, `modelDurationMs`, `toolDurationMs`, `toolCalls`, `toolErrors`, `cacheHitRate()`, and lossless `usageBreakdown`.
* **Durable recovery contract**: single control-plane entry `SessionEntry.Checkpoint` with `IDLE / SUSPENDED / INTERRUPTED` recovery, O(1) tail-leaf `SessionStore.appendIfLeaf(...)`, best-effort prefix durability, and explicit at-least-once tool recovery semantics (see [docs/v0.4-design.md](docs/v0.4-design.md)).
* **Security defaults**: `HttpClient.Redirect.NEVER`, credential redaction via `SecretRedactor`, ReDoS-safe `BoundedRegex`, `Workspace` defaulting to confined `READ_ONLY` (`bash` opt-in with pluggable `CommandRunner` + `SandboxPolicy`), and MCP tool annotations defaulting to `UNTRUSTED` (see [docs/security-model.md](docs/security-model.md)).

</details>

---

## Install

Requires **Java 21+** (and Spring Boot 4.x if using `ji-spring-boot-starter`).

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

<details>
<summary>Full BOM &amp; optional modules (Workspace, MCP, ACP, Eval, Spring Boot 4)</summary>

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

  <!-- Optional: Workspace file/bash tools, SkillSources & JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- Optional: Sandboxed Code Mode (GraalJS Community + Virtual Threads) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-codemode</artifactId>
  </dependency>

  <!-- Optional: Standalone MCP client (Session + Stateless 2026-07-28) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- Optional: ACP v1 stdio server for JetBrains IDEs & Zed -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- Optional: VCR record/replay, Grader & concurrent Eval suites -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-eval</artifactId>
    <scope>test</scope>
  </dependency>

  <!-- Optional: Spring Boot 4 auto-configuration -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

</details>

### Modules

| Module | Artifact | Purpose |
|---|---|---|
| **Core** | `ji-agent-core` | Pure runtime (Jackson 3 only): models, agent loop, sessions, checkpoints, middleware, `ToolSearch`, `Skills`, async `Subagents` |
| **Workspace** | `ji-agent` | Confined file tools, pluggable `CommandRunner` + `SandboxPolicy`, `SkillSources`, `JsonlSessionStore` |
| **Code Mode** | `ji-codemode` | Sandboxed ES2024 programmatic tool calling (`CodeMode`, `CodeSandbox`) with concurrent `Promise.all` & TS declarations |
| **MCP** | `ji-mcp` | Standalone MCP client (`Session` + `Stateless`) with `UNTRUSTED` default tool annotations |
| **ACP** | `ji-acp` | Zero-extra-dependency ACP v1 JSON-RPC server connecting any `Agent` to JetBrains IDEs & Zed |
| **Eval** | `ji-eval` | `MockChatModel`, bidirectional VCR JSONL record/replay, `Grader`, and Virtual-Thread `Eval` suites |
| **Spring Boot 4** | `ji-spring-boot-starter` | Declarative `ji.*` auto-configuration, proxy-safe `@Tool` scanning, Fat-JAR `Skills`, Micrometer observations |

---

## Recipes

### 1. OpenAI-Compatible Providers (DeepSeek / OpenRouter), Retry & Fallback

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

### 2. Workspace, Durable Sessions, Prefix `fork()` & Compaction

```java
Workspace ws = Workspace.of(Path.of(".")).readOnly();

Agent agent = Agent.builder(resilient)
        .plugin(ws)                                 // confined file tools + AGENTS.md + .agents/skills
        .interceptor(Compactor.of(fastModel))       // non-destructive context compaction
        .build();

try (SessionManager sessions = ws.sessions(agent)
                .modelRegistry(ModelRegistry.of(resilient, fastModel))
                .build();
        AgentSession session = sessions.open("session-1")) {
    session.run("Design the authentication module.");
    String checkpointId = sessions.leafId("session-1");
    session.run("Explore an OAuth2 design.");

    // Fork a clean linear branch from any prior checkpoint without mutating session-1
    try (AgentSession alt = sessions.fork(session, checkpointId, "session-1-passkeys")) {
        alt.run("Now evaluate passkeys instead.");
    }
}
```

### 3. Spring Boot 4 Declarative Configuration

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

## Documentation & Verification

* **[Integration Guide (English)](docs/integration-guide.md)** · **[完整接入文档 (简体中文)](docs/integration-guide.zh-CN.md)**
* **[Durable Recovery Design](docs/v0.4-design.md)** · **[Security Model](docs/security-model.md)**
* **[Runnable Examples](examples/src/main/java/io/github/bubbletea007/ji/examples)**: `MinimalAgentExample`, `CompatibleProviderExample`, `AcpStdioExample`, `FullStackCodingAgentExample`, `CodeModeEvalBenchmarkExample`

```bash
./mvnw clean verify
```

---

## License & Acknowledgments

MIT License — see [LICENSE](LICENSE) and [NOTICE](NOTICE).  
Core runtime philosophy inspired by [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi), re-engineered from first principles in idiomatic Java 21 and Spring Boot 4.
