# Architecture, Modules & Execution Lifecycle

**English** | [简体中文](architecture-and-modules.zh-CN.md) | [Docs Home](../README.md)

This page explains how `ji-agent` is packaged, which Maven artifacts your application actually needs, and how a single prompt flows through the runtime loop.

---

## 1. Which Maven Modules Do I Need?

`ji-agent` uses a **9-module pure star topology** around `ji-agent-core` (plus the zero-source `ji-agent` umbrella) so a microservice never pulls in GraalJS, MCP SDK, YAML parsing, or filesystem tools unless it explicitly opts in.

| Your Scenario | Maven Artifact(s) | Extra Third-Party Runtime Deps |
|---|---|---|
| Backend / microservice agent calling Java/HTTP/DB `@Tool`s, structured outputs, sessions, `ToolSearch`, `Compactor`, `Subagents` | `ji-agent-core` | Jackson 3 (`tools.jackson.core:jackson-databind`) only |
| Local coding / ops agent needing confined file tools (`read`/`write`/`edit`/`grep`), `bash`, `CommandRunner`/`SandboxPolicy`, `AGENTS.md` | `ji-workspace` | None beyond `ji-agent-core` |
| Crash-healing local JSONL file persistence (`JsonlSessionStore`) | `ji-session-jsonl` | None beyond `ji-agent-core` |
| `agentskills.io` `SKILL.md` progressive disclosure (`Skills`, `SkillSources`, BM25 `search_skills`) | `ji-skills` | `org.snakeyaml:snakeyaml-engine` 3.0+ (Apache-2.0) |
| All-in-one convenience bundle (`core` + `workspace` + `session-jsonl` + `skills`) | `ji-agent` | Zero-source umbrella (transitive `snakeyaml-engine` via `ji-skills`) |
| Complex multi-tool batching & filtering via sandboxed ES2024 `Promise.all` scripts | `ji-codemode` | GraalJS Community 25.6+ (MIT / UPL-1.0) |
| Connecting external Model Context Protocol (MCP) tool servers | `ji-mcp` | Official `io.modelcontextprotocol.sdk:mcp` 2.2+ |
| Exposing your `Agent` to JetBrains IDEs or Zed editor over ACP v1 | `ji-acp` | None beyond `ji-agent-core` |
| Unit-test mocks (`MockChatModel`), VCR replay, production `SessionReplay`, CI `Eval` | `ji-eval` (`<scope>test</scope>`) | None beyond `ji-agent-core` |
| Declarative `application.yml` (`ji.*`) & `@Tool` bean scanning in Spring Boot 4.2+ | `ji-spring-boot-starter` | Spring Boot 4 `autoconfigure` |

> **Core Purity Guarantee (ArchUnit-Enforced)**: `ji-agent-core` has four strictly acyclic packages (`ji.ai → ji.core → {ji.session, ji.middleware}`), zero filesystem/process I/O, zero SLF4J, and zero third-party types in any public API signature. Even built-in middleware (`ji.middleware`) uses **only** public APIs of `ji.ai` and `ji.core`.

---

## 2. `AgentTool` vs. `AgentInterceptor` vs. `AgentPlugin`

When extending an `Agent`, choose among three orthogonal extension points:

| Extension Point | Purpose | Built-in Examples |
|---|---|---|
| **`AgentTool<I>`** (or `@Tool`) | Adds a callable action the LLM (or nested tools) can invoke | Your `@Tool` methods, `StandardTools`, `agent.asTool(...)`, `Handoff.to(...)` |
| **`AgentInterceptor`** | Wraps execution stages (`Run`, `Turn`, `Model`, `Tool`) to observe, guard, cache, retry, or suspend | `Approval`, `Compactor`, `Interceptors.loopGuard(...)`, OpenTelemetry bridge |
| **`AgentPlugin`** | Build-time bundle that registers multiple tools, interceptors, and system prompt sections together on `Agent.Builder` | `Workspace`, `Skills`, `ToolSearch`, `Subagents`, `CodeMode`, `McpPlugin` |

---

## 3. The 4-Stage Execution Lifecycle (`Run → Turn → Model → Tool`)

Every `agent.run(...)`, `agent.stream(...)`, or `session.run(...)` executes a symmetric, 4-stage nested loop:

```mermaid
flowchart TD
    Caller["Caller: agent.stream(prompt).complete()"]
    IRun["1. interceptRun (Run budget, tracing span, parallel input guardrail)"]
    ITurn["2. interceptTurn (Turn counter, Compactor check, softLanding)"]
    IModel["3. interceptModel (Dynamic tail context, escalateModel, HTTP/2 SSE stream)"]
    CheckTools{"Assistant emitted<br/>tool calls?"}
    Batch["ToolBatch Scheduler (Virtual Threads)<br/>Read-only / non-destructive tools run in parallel;<br/>destructive tools form read-after-write barriers"]
    ITool["4. interceptTool (Approval, loopGuard, read-only cache, output offload)"]
    Exec["Execute AgentTool / @Tool (with RunContext & CancellationToken)"]
    Done["Return immutable AgentResponse (text, messages, usageBreakdown, metrics)"]

    Caller --> IRun --> ITurn --> IModel --> CheckTools
    CheckTools -- "No (Final answer)" --> Done
    CheckTools -- "Yes" --> Batch --> ITool --> Exec
    Exec -- "Append ToolResult(s) & next turn" --> ITurn
    ITool -- "ToolResult.suspended() (Durable Approval)" --> Done
```

### How Parallel Tool Scheduling Works Safely

By default, `Agent` uses `ToolExecutionMode.PARALLEL` on Java 21 Virtual Threads:
* **Non-destructive tools** (e.g. `@Tool(readOnly = true)` or default `@Tool`) returned in the same LLM turn execute **concurrently**.
* **Destructive tools** (`@Tool(destructive = true)`, `.destructive()`, or remote `UNTRUSTED` MCP tools) automatically act as **sequential read-after-write (RAW) barriers**: all preceding read calls finish first, the destructive call executes alone, and subsequent calls resume afterward.
* You can override scheduling per tool with `ToolConcurrency.SEQUENTIAL` or `ToolConcurrency.PARALLEL`.

---

**← Previous:** [Spring Boot 3.x & Manual Wiring](../getting-started/spring-boot-3-and-others.md) · **Next →** [Sessions & Trusted `RunContext`](sessions-and-context.md)
