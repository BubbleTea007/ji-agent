# Multi-Agent Collaboration Patterns (`asTool`, `Handoff`, `Subagents`)

**English** | [简体中文](multi-agent-patterns.zh-CN.md) | [Docs Home](../README.md)

`ji-agent` ships three orthogonal multi-agent primitives in `ji-agent-core` (zero external dependencies). Pick the pattern that matches how conversation history and control flow should move between agents.

---

## 1. Decision Matrix: Which Multi-Agent Primitive Fits My Workflow?

| Question | `agent.asTool(...)` | `Handoff.to(...)` | `Subagents` (`AgentPlugin`) |
|---|---|---|---|
| **Execution model** | Synchronous single-call RPC (parent waits) | Peer-to-peer control transfer (sticky specialist) | Async background Fork-Join on Virtual Threads |
| **Conversation history** | Isolated child context (parent sees only summary output) | **Shared** session history (`session.agent()` switches to target) | Isolated per-task child sessions (continuable by `task_id`) |
| **Best for** | Delegating a focused lookup/summarization subtask without polluting parent context | Customer support routing (`Triage → Billing ↔ TechSupport`) | Fanning out 4 parallel codebase/research workers and awaiting `ALL` or `ANY` |
| **Token & cancellation propagation** | Automatic (`CancellationToken` + `RunContext` + lossless `usageBreakdown`) | Automatic (`maxHandoffs` ping-pong guard + outer session interceptors preserved) | Automatic (orphan workers cancelled when parent run exits; single-count token roll-up) |

```mermaid
flowchart LR
    subgraph P1["1. agent.asTool (Sync RPC)"]
        Lead1["Lead Agent"] -- "calls tool" --> Sub1["Specialist (isolated history)"]
        Sub1 -- "returns answer" --> Lead1
    end
    subgraph P2["2. Handoff.to (Sticky Transfer)"]
        Triage["Triage Agent"] -- "transfers active agent" --> Billing["Billing Agent (same session history)"]
    end
    subgraph P3["3. Subagents (Async Fork-Join)"]
        Coord["Coordinator"] -- "spawn_agent x3" --> W["Virtual-Thread Workers 1..3"]
        W -- "await_agent (ALL / ANY)" --> Coord
    end
```

---

## 2. Pattern 1: Synchronous Sub-Agent (`agent.asTool`)

Wrap any `Agent` as an `AgentTool` on a parent agent in one line. Ideal when a specialist needs noisy intermediate tool calls (e.g., searching 15 docs) and the parent only needs the distilled answer:

```java
Agent docResearcher = Agent.builder(fastModel)
        .systemPrompt("Search internal docs and return a concise 3-bullet answer with citations.")
        .tools(searchDocsTool, readDocTool)
        .maxTurns(8)
        .build();

Agent leadArchitect = Agent.builder(strongModel)
        .systemPrompt("You design distributed systems. Delegate doc lookups to research_docs.")
        .tool(docResearcher.asTool("research_docs", "Delegate internal documentation research"))
        .build();
```

---

## 3. Pattern 2: Peer Control Transfer (`Handoff.to`)

`Handoff` transfers ownership of the **active `AgentSession`** to another specialist. Subsequent user messages in that session route directly to the new specialist until another handoff occurs:

```java
import io.github.bubbletea007.ji.core.Handoff;

Agent billingSpecialist = Agent.builder(strongModel)
        .systemPrompt("You resolve billing disputes and refunds.")
        .toolsFrom(billingService)
        .build();

Agent triageAgent = Agent.builder(fastModel)
        .systemPrompt("Greet the user and transfer billing issues to the billing specialist.")
        .tool(Handoff.to("transfer_to_billing", "Transfer conversation to billing specialist", billingSpecialist))
        .maxHandoffs(5) // Prevents infinite A <-> B handoff loops
        .build();

try (AgentSession session = triageAgent.newSession()) {
    session.run("I was charged twice on order ORD-42.");
    // Triage handed off to billingSpecialist and billingSpecialist replied!
    // Next turn goes straight to billingSpecialist:
    session.run("Yes, please refund the duplicate charge.");
}
```

> **Circular graphs (`Billing <-> Triage`)**: Pass a `Supplier<Agent>` overload (`Handoff.to(name, desc, () -> triageAgent)`) to wire bidirectional handoffs cleanly. Session/run-level interceptors (like `Approval` or security guardrails) remain active across handoffs and can never be downgraded by a target specialist.

---

## 4. Pattern 3: Async Background Fork-Join (`Subagents`)

`Subagents` (`ji.middleware`) equips a coordinator with three tools — `spawn_agent`, `await_agent` (blocking wait or non-blocking status snapshot with `timeout_seconds=0`), and `cancel_agent` — backed by structured Virtual-Thread lifecycles:

```java
import java.time.Duration;
import io.github.bubbletea007.ji.middleware.Subagents;

Subagents team = Subagents.builder()
        .agent("researcher", "Explore modules and cite exact files/lines", docResearcher)
        .agent("security_auditor", "Audit SQL, auth, and sandbox boundaries", auditorAgent)
        .maxConcurrent(4)
        .maxTotalSpawns(16)
        .defaultSubagentTimeout(Duration.ofMinutes(2))
        .build();

Agent coordinator = Agent.builder(strongModel)
        .systemPrompt("Spawn parallel specialists for independent modules, then synthesize findings.")
        .plugin(team)
        .build();
```

* **Multi-turn subagent continuation**: The coordinator can pass an existing `task_id` back to `spawn_agent` to ask a completed subagent a follow-up question in its preserved child session.
* **Zero orphan leaks**: If the parent run finishes, times out, or is cancelled via `CancellationToken`, all still-running background subagents are automatically cancelled before `AgentResponse` returns.

---

**← Previous:** [Tools & Progressive Discovery](tools-and-discovery.md) · **Next →** [Model Providers, Gateways & Failover](../guides/model-providers.md)
