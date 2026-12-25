# Human-in-the-Loop Approvals (`Approval.durable()` & `Approval.Handler`)

**English** | [简体中文](human-in-the-loop.zh-CN.md) | [Docs Home](../README.md)

High-stakes actions (issuing refunds, running SQL migrations, writing files, or calling remote `UNTRUSTED` MCP tools) often require explicit human confirmation. `ji-agent` offers two approval modes built on the same `Approval` interceptor.

---

## 1. Choosing Between `Approval.durable()` and Synchronous `Approval.Handler`

| Dimension | Mode A: Synchronous In-Process (`Approval.Handler`) | Mode B: Durable Suspend/Resume (`Approval.durable()`) |
|---|---|---|
| **How it waits** | Runs `handler.review(req, cancel)` directly on the current Virtual Thread | Run exits immediately with `res.isSuspended() == true`; **zero parked threads** |
| **Survives pod restarts / minutes-to-days delay?** | No (in-process stack only) | **Yes** — persisted as `SessionEntry.Checkpoint(SUSPENDED)` in `SessionStore` |
| **Multi-pod load balancer friendly?** | Requires sticky routing to the waiting JVM | **Yes** — any pod sharing the `SessionStore` can resume via `appendIfLeaf` CAS |
| **Best for** | CLI prompts, desktop apps, ACP IDEs, nested `CodeMode` scripts | Stateless HTTP APIs, Slack/DingTalk/Feishu approval cards, async enterprise workflows |

---

## 2. Mode B (Recommended for Web Backends): Durable Suspend & HTTP `/approve`

```mermaid
sequenceDiagram
    participant UI as Frontend / IM Card
    participant PodA as Pod A (POST /chat)
    participant DB as SessionStore (DB / JSONL)
    participant PodB as Pod B (POST /approve)

    UI->>PodA: POST /sessions/s1/chat ("Refund order ORD-42")
    PodA->>DB: Append User + Assistant(ToolCall: refundOrder) + Checkpoint(SUSPENDED)
    PodA-->>UI: 202 Accepted { suspended: true, pendingTools: [{ toolCallId, toolName, arguments }] }
    Note over PodA: Pod A evicts idle session & frees all memory
    UI->>PodB: POST /sessions/s1/approve { toolCallId: "call_1", approved: true }
    PodB->>DB: open("s1") + atomic appendIfLeaf(CLAIMED)
    PodB->>PodB: Execute refundOrder() & continue LLM turn
    PodB->>DB: Append ToolResult + final Assistant reply
    PodB-->>UI: 200 OK { suspended: false, reply: "Order ORD-42 has been refunded." }
```

### Complete Backend Service & Controller Example

```java
import java.util.List;
import java.util.Map;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.session.SessionManager;

// 1. Register Approval.durable() on your Agent blueprint:
Agent agent = Agent.builder(model)
        .toolsFrom(billingTools) // @Tool(destructive = true) on refundOrder(...)
        .interceptor(Approval.durable()
                .forDestructive() // Or .forTools("refundOrder", "bash") / .skipReadOnly() / .when(pred)
                .build())
        .build();

// 2. Endpoint 1 — Run user message; return pending tool calls if suspended:
public ApiReply chat(SessionManager sessions, String sessionId, String userPrompt) {
    AgentSession session = sessions.open(sessionId);
    try {
        AgentResponse res = session.run(userPrompt);
        if (res.isSuspended()) {
            AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
            return ApiReply.suspended(pending.toolCalls()); // Send toolCallId, toolName, arguments to UI
        }
        return ApiReply.completed(res.text());
    } finally {
        sessions.evictIfIdle(sessionId); // Safe to release JVM cache; checkpoint is durable in SessionStore
    }
}

// 3. Endpoint 2 — Receive human decision on any pod and resume execution:
public ApiReply submitDecision(
        SessionManager sessions, String sessionId, String toolCallId, boolean approved, String denyReason) {
    AgentSession session = sessions.open(sessionId);
    try {
        Approval.Decision decision = approved
                ? Approval.Decision.approved() // Or Approval.Decision.approved(editedArgs)
                : Approval.Decision.denied(denyReason); // Or Approval.Decision.deniedAndTerminate(denyReason)

        AgentResponse res = session.resume(AgentSession.ResumeInput.decisions(Map.of(toolCallId, decision)))
                .complete();
        // Convenience factories: ResumeInput.approve(id), deny(id, reason), denyAndTerminate(id, reason), toolResults(list)

        if (res.isSuspended()) {
            return ApiReply.suspended(session.pendingExecution().orElseThrow().toolCalls());
        }
        return ApiReply.completed(res.text());
    } finally {
        sessions.evictIfIdle(sessionId);
    }
}
```

### Crash Recovery (`PendingPhase.INTERRUPTED`)

What if a pod crashes mid-run (for example, right after persisting a user message or mid-tool batch)?
* Calling `session.run(...)` on a `SUSPENDED` or `INTERRUPTED` session fails fast with `JiException(SESSION)` so history is never corrupted.
* Inspect `session.pendingExecution()`:
  * If `phase() == PendingPhase.SUSPENDED` → call `session.resume(new AgentSession.ResumeInput(...))` with human decisions.
  * If `phase() == PendingPhase.INTERRUPTED` → call zero-arg `session.resume().complete()` to replay unpaired tool calls (**at-least-once** semantics; keep side-effecting tools idempotent!).

---

## 3. Mode A: Synchronous In-Process `Approval.Handler`

For CLI tools, desktop apps, ACP IDE integrations, or nested `CodeMode` scripts where the stack frame stays in memory:

```java
import io.github.bubbletea007.ji.core.Approval;

Approval liveApproval = Approval.builder((req, cancel) -> {
            // For CLI/desktop, prompt synchronously; for async UI callbacks,
            // register a CompletableFuture<Approval.Decision> keyed by req.requestId()
            // BEFORE notifying the UI, then wait with cancel.await(future).
            return promptUser(req.toolName(), req.arguments())
                    ? Approval.Decision.approved()
                    : Approval.Decision.denied("Rejected by user");
        })
        .forDestructive()
        .build();
```

---

**← Previous:** [Custom Database / Redis `SessionStore`](custom-session-store.md) · **Next →** [Guardrails, Budgets & Context Compaction](guardrails-and-compaction.md)
