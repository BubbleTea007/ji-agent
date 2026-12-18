# Exceptions (`JiException.Code`) & Events Reference

**English** | [简体中文](exceptions-and-events.zh-CN.md) | [Docs Home](../README.md)

All runtime failures in `ji-agent` surface as `JiException` (`RuntimeException`) carrying a typed `JiException.Code`, optional HTTP status, `retryable()` flag, and optional `retryAfter()` duration.

---

## 1. `JiException.Code` Matrix & HTTP Mapping

| `JiException.Code` | Trigger | `retryable()` | Suggested REST API Mapping |
|---|---|---|---|
| `AUTH` | Missing API key or HTTP 401/403 from LLM provider | `false` (`withFallback` can switch provider) | `502 Bad Gateway` (alert ops) |
| `PROVIDER` | Upstream LLM HTTP 4xx/5xx, SSE disconnect, or wire error | `true` on 429/5xx/network jitter (honors `retryAfter()`) | `503 Service Unavailable` |
| `TIMEOUT` | TTFB, SSE idle, HTTP total, or `Agent.runTimeout` exceeded | `true` for transport timeout before first delta | `504 Gateway Timeout` |
| `ABORTED` | Cancelled via `CancellationToken` or `session.abort()` | `false` | `499 Client Closed Request` / close SSE |
| `BUDGET_EXCEEDED` | Hit `maxTurns`, `maxTotalTokens`, or `maxHandoffs` ceiling | `false` | `422 Unprocessable Entity` |
| `GUARDRAIL` | Tripped `Interceptors.parallelGuard(...)` input/safety check | `false` | `400 Bad Request` |
| `INVALID_JSON` | Malformed JSON or structured output schema mismatch | `false` | `502 Bad Gateway` |
| `INVALID_CONFIG` | Invalid builder config, missing `-parameters`, or `SandboxPolicy` violation | `false` (fail-closed) | Fail startup / `500 Internal Server Error` |
| `TOOL` | Tool validation, confinement escape block, or unhandled tool failure | `false` | `400` / `500` |
| `SESSION` | Calling `run()` on a `SUSPENDED`/`INTERRUPTED` session, or store I/O error | `false` | `409 Conflict` (prompt resume) |
| `INTERNAL` | Unexpected internal runtime failure | `false` | `500 Internal Server Error` |

---

## 2. `AgentEvent` Lifecycle Payloads (`ji.core`)

Subscribe per-agent (`Agent.Builder.onEvent`), per-session (`session.subscribe`), or per-request (`agent.stream(...).onEvent`). All listeners are **fault-isolated** (exceptions route to `Agent.Builder.onError` and never crash the agent run):

| Event Subtype | Emitted When |
|---|---|
| `AgentEvent.AgentStart` | A run begins |
| `AgentEvent.TurnStart` | A new model-tool loop iteration starts (`turn` 1..N) |
| `AgentEvent.MessageStart` | Assistant message streaming begins |
| `AgentEvent.MessageUpdate` | Incremental SSE delta arrives (`text`, `thinking`, or partial `toolCall`) |
| `AgentEvent.MessageEnd` | Full `Message.Assistant` for the turn completes |
| `AgentEvent.ToolExecutionStart` | A tool begins execution (carries `toolCallId` and optional `parentToolCallId`) |
| `AgentEvent.ToolExecutionProgress` | Tool emits intermediate progress via `ctx.emitProgress(...)` |
| `AgentEvent.ToolExecutionEnd` | Tool finishes (emitted **exactly once** per started tool call, even on skip/cancel) |
| `AgentEvent.Handoff` | Active session ownership transfers via `Handoff.to(...)` |
| `AgentEvent.TurnEnd` | Turn completes with assistant message and collected tool results |
| `AgentEvent.AgentEnd` | Run completes normally (or suspends cleanly on `Approval.durable()`) |
| `AgentEvent.AgentFailed` | Run terminates with an unhandled exception |

> **Forward-compatibility rule**: `AgentEvent` and `SessionEvent` are `sealed` interfaces. New capabilities arrive as new `permits` subtypes — keep a `default -> {}` branch in `switch` expressions across minor upgrades.

---

## 3. `SessionEvent` Lifecycle Payloads (`ji.session`)

Emitted by `SessionManager.Builder.onEvent(...)`:

| Event Subtype | Emitted When |
|---|---|
| `SessionEvent.Started` | Session opened or created in `SessionManager` |
| `SessionEvent.StateChanged` | Model, thinking level, system prompt, active tools, or active specialist changed |
| `SessionEvent.Compacted` / `CompactFailed` | Context compaction succeeded or failed |
| `SessionEvent.Forked` | New prefix-branched session created via `sessions.fork(...)` |
| `SessionEvent.Renamed` | Session title updated atomically in `SessionHeader` |
| `SessionEvent.Reset` | Session history cleared |
| `SessionEvent.Evicted` | Idle session evicted from in-memory cache (`evictIfIdle` / `evictIdleOlderThan` / `maxActiveSessions`) |
| `SessionEvent.Closed` | Session explicitly closed via `session.close()` |

---

**← Previous:** [Spring Boot `ji.*` Configuration Reference](spring-properties.md) · **Next →** [Security & Threat Model](security-model.md)
