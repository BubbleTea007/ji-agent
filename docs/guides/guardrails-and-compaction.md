# Guardrails, Budgets & Context Compaction

**English** | [简体中文](guardrails-and-compaction.zh-CN.md) | [Docs Home](../README.md)

Unbounded agent loops burn tokens, repeat failing tool calls, or overflow context windows. `ji-agent` ships hard runtime budgets on `Agent.Builder` plus composable production interceptors in `Interceptors` and `Compactor` (`ji.middleware`).

---

## 1. Hard Runtime Budgets

Always set explicit upper bounds on production agents so runaway loops terminate deterministically with `JiException.Code.BUDGET_EXCEEDED` or `TIMEOUT`:

```java
Agent agent = Agent.builder(model)
        .maxTurns(25)                       // Max model-tool round trips per run (default 50; 0 = unlimited)
        .maxHandoffs(5)                     // Max specialist handoff hops per run (default 10)
        .maxTotalTokens(120_000)            // Cumulative token ceiling across parent + subagents
        .runTimeout(Duration.ofSeconds(60)) // Wall-clock deadline per run
        .build();
```

---

## 2. Built-In Guardrail Interceptors (`Interceptors`)

Compose interceptors cleanly with `.andThen(...)`:

| Factory | What It Protects Against |
|---|---|
| `Interceptors.dynamicContext(call -> ...)` | Appends volatile per-turn state (current timestamp, turn budget) to the tail of the prompt **without mutating `systemPrompt` or polluting KV-cache** |
| `Interceptors.parallelGuard(call -> ...)` | Runs an async input/safety check concurrently with the LLM stream; zero added latency on safe requests, immediate stream cancellation + `Code.GUARDRAIL` on violation |
| `Interceptors.loopGuard(maxRepeats)` | Detects identical repeated `(toolName, canonicalArgs)` calls and returns a corrective error before burning turns |
| `Interceptors.requireBefore("refund", "lookup")` | Enforces temporal tool prerequisites (or custom FSM rules via `Interceptors.toolPolicy(...)`) |
| `Interceptors.offloadToolOutput(maxChars, store)` | Offloads huge tool payloads (e.g. >32 KB logs) to external storage/files and leaves a compact summary + pointer in context (or use `truncateToolOutput(maxChars)`) |
| `Interceptors.cacheReadOnlyTools(ttl, maxEntries)` | Caches `readOnly` tool results per session/instance (never share a single cache instance across tenants!) |
| `Interceptors.softLanding(turnThreshold, timeThreshold)` | Injects a wrap-up hint before hitting hard `maxTurns`/`runTimeout` so the agent summarizes gracefully instead of throwing `BUDGET_EXCEEDED` |
| `Interceptors.verifyBeforeFinish(maxRetries, check)` | Prevents premature completion until a deterministic verifier (e.g. tests or schema check) passes |
| `Interceptors.escalateModel(strongModel, errorStreak)` | Automatically upgrades from a fast model to a frontier model after consecutive tool errors |
| `Interceptors.limitToolConcurrency(maxPermits)` | Caps concurrent Virtual-Thread tool executions to protect downstream DB connection pools |

```java
import java.time.Duration;
import java.time.Instant;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.middleware.Interceptors;

AgentInterceptor productionStack = Interceptors.dynamicContext(
                call -> "UTC now: " + Instant.now() + " (turn " + call.turn() + ")")
        .andThen(Interceptors.parallelGuard(
                call -> call.inputMessages().toString().contains("DROP TABLE") ? "Blocked destructive SQL" : null))
        .andThen(Interceptors.truncateToolOutput(32_000))
        .andThen(Interceptors.loopGuard(3))
        .andThen(Interceptors.softLanding(18, Duration.ofSeconds(45)))
        .andThen(Interceptors.escalateModel(strongModel, 2));

Agent agent = Agent.builder(fastModel)
        .interceptor(productionStack)
        .maxTurns(20)
        .runTimeout(Duration.ofSeconds(60))
        .build();
```

---

## 3. Non-Destructive Context Compaction (`Compactor`)

In long multi-turn sessions, `Compactor` keeps prompts within the model's context window **without deleting raw entries from your `SessionStore` journal**:

1. **Proactive threshold compaction**: Triggers automatically when estimated tokens (CJK-aware) approach `contextWindow - reserveTokens`, summarizing older turns while preserving the most recent `keepRecentTokens` verbatim (including `TOOL_ERROR` markers so the agent doesn't repeat failed actions).
2. **Reactive overflow recovery**: If the provider returns a context-length-exceeded HTTP error, `Compactor` forces progressive compaction (including oversized `ToolResult` tails) and transparently retries the turn.

```java
import io.github.bubbletea007.ji.middleware.Compactor;

// 1. Automatic compaction via interceptor:
Compactor compactor = Compactor.of(fastSummarizerModel, 16_384, 20_000)
        .withContextWindow(128_000);

Agent agent = Agent.builder(primaryModel)
        .interceptor(compactor)
        .build();

// 2. Manual compaction persisted into SessionManager (e.g. "/compact" user command):
compactor.summarize(session.messages(), "Preserve all file paths, SQL queries, and final decisions.")
        .ifPresent(c -> sessions.compact(session, c));
```

---

**← Previous:** [Human-in-the-Loop Approvals](human-in-the-loop.md) · **Next →** [Workspace, MCP & IDE ACP Server](workspace-mcp-acp.md)
