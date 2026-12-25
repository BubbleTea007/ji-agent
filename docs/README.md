# `ji-agent` Documentation

**English** | [简体中文](README.zh-CN.md) | [Back to Project README](../README.md)

Welcome to the `ji-agent` documentation. The docs are organized into four clear tracks so you can go from your first runnable agent to a production multi-tenant deployment without wading through kernel internals.

---

## 1. Getting Started (5 Minutes)

Start here if you are integrating `ji-agent` into a project for the first time.

* **[Pure Java 21 Quickstart](getting-started/quickstart-java.md)** — Maven/Gradle setup, zero-API-key offline run, live LLM streaming, `@Tool` `-parameters` setup, and structured outputs.
* **[Spring Boot 4 Web Quickstart](getting-started/quickstart-spring-boot.md)** — End-to-end Spring Boot 4 service with `application.yml`, `@Tool` Spring beans, trusted `RunContext`, and an `SseEmitter` streaming `@RestController`.
* **[Spring Boot 3.x & Manual `@Bean` Wiring](getting-started/spring-boot-3-and-others.md)** — How to wire `ji-agent-core` into Spring Boot 3.x, Quarkus, Micronaut, or Vert.x in 15 lines with zero Jackson 2 / Jackson 3 classpath conflicts.

---

## 2. Core Concepts & Decision Guides (15 Minutes)

Read these short visual guides to pick the right primitive for your architecture.

* **[Architecture, Modules & Execution Lifecycle](concepts/architecture-and-modules.md)** — Which Maven modules to pick and how a request flows through `Run → Turn → Model → Tool`.
* **[Sessions & Trusted `RunContext`](concepts/sessions-and-context.md)** — When to use stateless `Agent.run(...)`, in-memory `AgentSession`, or durable `SessionManager`, and how to pass `userId`/`tenantId` safely without `ThreadLocal`.
* **[Tools & Progressive Discovery](concepts/tools-and-discovery.md)** — Choosing between `@Tool`, `AgentTool`, `ToolSearch` (100+ tools), `Skills` (`SKILL.md`), and sandboxed `CodeMode` (GraalJS).
* **[Multi-Agent Collaboration Patterns](concepts/multi-agent-patterns.md)** — Choosing between synchronous `agent.asTool(...)`, sticky `Handoff.to(...)`, and async Virtual-Thread `Subagents`.

---

## 3. Production How-To Playbooks

Copy-pasteable recipes for real backend engineering tasks.

* **[Model Providers, Gateways & Failover](guides/model-providers.md)** — OpenAI, Anthropic, Gemini, DeepSeek, Qwen (DashScope), GLM, Ollama/vLLM, custom mTLS `HttpClient`, `HttpInterceptor`, retries, and fallback chains.
* **[Custom Database / Redis `SessionStore`](guides/custom-session-store.md)** — Persist multi-turn conversations and durable checkpoints in PostgreSQL, MySQL, or Redis in ~50 lines using `SessionEntry.toJson()` / `fromJson()`.
* **[Human-in-the-Loop Approvals](guides/human-in-the-loop.md)** — Synchronous in-process `Approval.Handler` vs. stateless multi-pod suspend/resume (`Approval.durable()` + HTTP `/approve` endpoint).
* **[Guardrails, Budgets & Context Compaction](guides/guardrails-and-compaction.md)** — Token/turn budgets, parallel input guardrails, loop breakers, large tool output offloading, and lossless `Compactor`.
* **[Workspace, MCP & IDE ACP Server](guides/workspace-mcp-acp.md)** — Path-confined file tools, pluggable `CommandRunner` + `SandboxPolicy`, remote MCP servers (`ji-mcp`), and JetBrains/Zed IDE integration (`ji-acp`).
* **[Testing, VCR Replay & CI Evaluation](guides/testing-and-eval.md)** — Unit testing with `MockChatModel`, freezing HTTP/tool calls with VCR cassettes, and turning production JSONL logs into CI regression gates (`SessionReplay`).
* **[Production Readiness Checklist](guides/production-checklist.md)** — Multi-tenant isolation, OpenTelemetry / Micrometer tracing, thread-pool propagation, and security redlines.

---

## 4. Reference & AI-Assisted Integration

* **[Spring Boot `ji.*` Configuration Reference](reference/spring-properties.md)** — Complete property dictionary, types, defaults, and startup failure diagnostics.
* **[Exceptions (`JiException.Code`) & Events Reference](reference/exceptions-and-events.md)** — Error codes, retryability matrix, `AgentEvent`, and `SessionEvent` lifecycle payloads.
* **[Security & Threat Model](reference/security-model.md)** — Explicit trust boundaries for file confinement, `bash` execution, `CodeSandbox`, and remote MCP annotations.
* **[AI Coding Assistant Skill (`SKILL.md`)](skill/ji-agent/SKILL.md)** & **[`llms.txt`](../llms.txt)** — Drop `docs/skill/ji-agent` into your own project's `.agents/skills/` so Claude Code, Cursor, or Antigravity writes idiomatic `ji-agent` code with zero hallucinations.
* **[Internal Kernel RFCs](reference/internals/v0.4-recovery-rfc.md)** — Frozen durable checkpoint state-machine specification for SDK contributors.
