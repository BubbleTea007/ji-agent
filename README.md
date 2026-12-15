<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/logo.svg">
  <img alt="ji-agent logo" src="docs/logo.svg" width="120" height="120">
</picture>

# ji-agent

**Dependency-lean, modular Java 21 AI Agent SDK**

[![CI](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/BubbleTea007/ji-agent/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.bubbletea007/ji-agent-core)](https://central.sonatype.com/artifact/io.github.bubbletea007/ji-agent-core)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**English** | [简体中文](README.zh-CN.md) | [Integration Guide](docs/integration-guide.md) | [接入文档 (中文)](docs/integration-guide.zh-CN.md)

</div>

> **Inspiration & Credit**: The core runtime architecture, execution loop, append-only session journal, non-destructive compaction, and composable interceptor philosophy of `ji-agent` are inspired by [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi), re-engineered from first principles in idiomatic **Java 21** and **Spring Boot 4**.

---

## Why `ji-agent`?

* **Single runtime dependency in core**: `ji-agent-core` depends **only** on `tools.jackson.core:jackson-databind` (Jackson 3) — zero vendor AI SDKs, zero OkHttp, zero Kotlin, zero Reactor, zero SLF4J, zero file/process I/O.
* **Native Java 21**: built directly on `java.net.http.HttpClient` HTTP/2 SSE streaming, Virtual Threads, `sealed interface`s, and `record`s.
* **Pi-inspired agent kernel primitives**:
  * **KV-cache-first protocol & streaming execution**: canonical sorted JSON serialization across all providers, OpenAI Responses leading `developer` prefix caching & Anthropic top-level automatic caching, segmented parallel tool batches with read-after-write barriers for destructive tools, streamed `ToolCallEnd` delta events, and zero-dependency `AgentResponse.Metrics` (`firstTokenMs`, `modelDurationMs`, `toolDurationMs`, `toolCalls`, `toolErrors`) and `AgentResponse.cacheHitRate()`.
  * **Unified `Agent`, `AgentSession` & `Handoff`**: immutable thread-safe `Agent` blueprint, stateful `AgentSession` with `steer()` / `followUp()` queues, cancellation, token/turn/timeout guardrails, subagent tools (`agent.asTool(...)`), peer-to-peer `Handoff`, and zero-cache-busting progressive `ToolSearch` for large MCP/tool catalogs.
  * **4-stage stack-scoped `AgentInterceptor` & zero-backdoor `ji.middleware`**: symmetric `Run → Turn → Model → Tool` around-interception paired with zero-dependency built-in middleware (`Interceptors.dynamicContext`, `parallelGuard`, `offloadToolOutput`, `truncateToolOutput`, `cacheReadOnlyTools`, `loopGuard`, `toolPolicy` / `requireBefore`, `softLanding`, `verifyBeforeFinish`, `limitToolConcurrency`, `escalateModel`), human-in-the-loop `Approval` + `SignalBus`, progressive `ToolSearch`, and non-destructive CJK-aware `Compactor` (using only public `ji.ai`/`ji.core` APIs).
  * **Linear append-only session journal (`SessionManager`)**: self-healing crash-tail JSONL log with O(1) header metadata (`title`, `parentSession`, `parentEntryId`, `metadata`), prefix `fork()`, `rename()`, and non-destructive `Compactor` (threshold + overflow auto-recovery + failure preservation).
  * **Durable suspend/resume (`SessionCheckpoint`)**: the single control-plane entry `SessionEntry.Checkpoint` with `IDLE / SUSPENDED / INTERRUPTED` recovery, value-driven `ToolResult.suspended(...)` with `Approval.durable()`, symmetric `AgentSession.resume()` / `resume(ResumeInput)` and `pendingExecution()`, best-effort prefix persistence with at-least-once tool recovery (never exactly-once), O(1) tail-leaf `SessionStore.appendIfLeaf(...)` claims, one-shot continuation streams, `SessionEvent.Evicted`, and host-driven `evictIdleOlderThan(...)` / `maxActiveSessions(...)` without background threads.
  * **Lossless usage & pluggable execution**: `AgentResponse.usageBreakdown` keyed by `(source, provider, modelId)` plus `AgentResponse.isSuspended()`, incremental `asTool` accounting, and `CommandRunner` + `SandboxPolicy` (`Workspace.withCommandRunner(...)`) for container/MicroVM backends with fail-closed capability negotiation.
* **Architecture purity & zero-reflection core enforced by ArchUnit**: 4 cycle-free core packages (`ji.ai -> ji.core -> {ji.session, ji.middleware}`), 6 zero-split-package published modules, zero `internal` package, zero Jackson/MCP type leakage in public APIs, and zero reflection in core runtime & built-in tools (reflection confined strictly to the opt-in user-binding adapters `Schema`, `SchemaDeriver`, `TypeToken`, `JsonCodec`, and `AgentTools`).

---

## Modules

| Module | Artifact | Description |
|---|---|---|
| **BOM** | `io.github.bubbletea007:ji-bom` | Standalone Bill of Materials aligning all `ji-*` versions |
| **Core** | `io.github.bubbletea007:ji-agent-core` | Pure core SDK (zero file/process I/O, zero Jackson annotations on public types): `ji.ai` (OpenAI Responses/Chat, Anthropic & Gemini HTTP/2 SSE `ChatModel`, `Chain`, `Models`, `HttpInterceptor`, `ModelRegistry`), `ji.core` (`Agent`, `AgentSession` with sticky `Handoff`, `RunContext`, `@Tool`, structured outputs, `AgentInterceptor`, `Approval`, `SessionCheckpoint`, `UsageKey`), `ji.middleware` (`Interceptors`, `Compactor`, `ToolSearch`, `SignalBus`), and `ji.session` (linear `SessionManager`, `SessionStore`) |
| **Workspace & Storage** | `io.github.bubbletea007:ji-agent` | Composable `Workspace` plugin (path-confined `read`/`write`/`edit`/`ls`/`find`/`grep` defaulting to `READ_ONLY`, plus opt-in `bash` backed by pluggable `CommandRunner` + `SandboxPolicy`; `WorkspaceResources`: `AGENTS.md`/`SKILL.md`) and `JsonlSessionStore` (O(1) tail conditional append, atomic header updates, crash-tail self-healing) |
| **MCP Client** | `io.github.bubbletea007:ji-mcp` | Standalone Model Context Protocol client (`McpPlugin`, `McpConnection`) supporting both session-based and stateless `2026-07-28` protocols with `UNTRUSTED` default tool annotations |
| **ACP v1** | `io.github.bubbletea007:ji-acp` | Zero-extra-dependency Agent Client Protocol (ACP v1) JSON-RPC 2.0 server (`AcpServer`, `AcpClient`, `AcpSessionFactory`) connecting any `Agent` or `SessionManager` to JetBrains IDEs & Zed over NDJSON stdio |
| **Eval & Testing** | `io.github.bubbletea007:ji-eval` | Zero-extra-dependency agent testing & CI evaluation (`MockChatModel`, `Vcr`, `RecordingChatModel` & `RecordingTools` VCR JSONL record/replay, `Grader` trajectory/combinators & LLM-as-a-Judge, concurrent `Eval` suites with JSON reports) |
| **Spring Boot 4** | `io.github.bubbletea007:ji-spring-boot-starter` | Auto-configuration for multi-model `ji.models.<name>.*` beans, `ModelsBuilderCustomizer`, prototype `Agent.Builder`, singleton `Agent`, `ModelRegistry`, `Compactor`, zero-extra-dep Micrometer `Observation` instrumentation, `AgentBuilderCustomizer` / `SessionManagerBuilderCustomizer`, and proxy-safe (JDK + CGLIB) `@Tool` discovery; `Workspace`/`JsonlSessionStore` use optional `ji-agent`, `McpPlugin` uses optional `ji-mcp` (missing modules fail fast) |

---

## Installation

**Requirements**: Java 21+ (Spring Boot 4.x if using `ji-spring-boot-starter`).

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
  <!-- Pure core SDK (single dependency: Jackson 3) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- Optional: Workspace tools, AGENTS.md/SKILL.md & JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- Optional: Standalone MCP client bridge (session + stateless 2026-07-28) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- Optional: Agent Client Protocol (ACP v1) IDE stdio server -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- Optional (usually test scope): agent testing, VCR replay & CI evaluation suites -->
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

---

## Quick Start

### 1. Two-Line Agent

```java
Agent agent = Agent.of(Models.openai("gpt-6.2-sol").build(), "You are a concise Java assistant.");
System.out.println(agent.run("Explain Java 21 virtual threads in 2 sentences.").text());
```

### 2. Zero-Boilerplate `@Tool` Binding & Streaming

```java
public final class WeatherService {
    @Tool(value = "Get forecast for a city", readOnly = true)
    public String forecast(@Description("City name") String city, Optional<Integer> days) {
        return city + ": sunny (" + days.orElse(1) + "d)";
    }
}

Agent agent = Agent.builder(Models.openai("gpt-6.2-sol").build())
        .systemPrompt("You are a helpful Java assistant.")
        .toolsFrom(new WeatherService())
        .build();

AgentResponse response = agent.stream("What's the weather in Hangzhou?")
        .onText(System.out::print)
        .complete();
```

### 3. OpenAI-Compatible Provider (DeepSeek / OpenRouter), Retry & Fallback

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

### 4. Composable `Workspace`, Linear Sessions, Prefix `fork()` & Non-Destructive Compaction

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
    session.run("Design the auth module.");
    String checkpointId = sessions.leafId("session-1");
    session.run("Try OAuth2.");

    // Fork a clean linear branch from any prior checkpoint without mutating session-1
    try (AgentSession alt = sessions.fork(session, checkpointId, "session-1-passkeys")) {
        alt.run("Now try passkeys instead.");
    }
}
```

### 5. Spring Boot 4 Declarative Configuration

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

## Documentation

* **[Complete Integration Guide (English)](docs/integration-guide.md)** — Models, tools, structured outputs, interceptors, HITL approvals, linear append-only sessions, compaction, workspace sandboxing, MCP, ACP v1, Eval, Spring Boot 4, error codes, and ArchUnit boundaries.
* **[完整接入文档 (简体中文)](docs/integration-guide.zh-CN.md)** — 从零到生产的完整中文接入指南。
* **Runnable Examples**: [`examples/`](examples/src/main/java/io/github/bubbletea007/ji/examples) (`MinimalAgentExample`, `CompatibleProviderExample`, `AcpStdioExample`).

---

## Build & Verify

```bash
./mvnw clean verify
```

---

## License & Acknowledgments

Licensed under the [MIT License](LICENSE). See [NOTICE](NOTICE) for attribution — core design inspired by [earendil-works/pi](https://github.com/earendil-works/pi).
