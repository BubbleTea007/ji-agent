# Sessions & Trusted Context (`Agent`, `AgentSession`, `SessionManager`, `RunContext`)

**English** | [简体中文](sessions-and-context.zh-CN.md) | [Docs Home](../README.md)

Understanding four types — `Agent`, `AgentSession`, `SessionManager`, and `RunContext` — gives you complete mastery over concurrency, multi-turn history, and multi-tenant isolation in `ji-agent`.

---

## 1. Decision Matrix: Which Entry Point Should My Endpoint Use?

| Workload | Entry Point | Thread-Safety & Ownership | Persistence |
|---|---|---|---|
| **Single-shot extraction, classification, or review API** | `agent.run(...)` or `agent.stream(...)` | `Agent` is immutable & thread-safe — share one singleton across all HTTP threads | None (stateless) |
| **CLI, desktop app, or single-node WebSocket chat** | `agent.newSession()` → `AgentSession` | Single-session owner; `close()` aborts any in-flight run cleanly | In-memory only |
| **Multi-pod HTTP chat, crash recovery, or durable approvals** | `sessions.open(sessionId)` → `AgentSession` | `SessionManager` is a thread-safe singleton caching active sessions with idle eviction | Pluggable `SessionStore` (DB / Redis / JSONL) |
| **Passing `userId`, `tenantId`, or auth principal into tools** | `stream(...).context(KEY, val)` → `RunContext` | Scoped to a single run; propagates across Virtual-Thread tool batches & subagents | Never persisted into LLM prompt history |

---

## 2. Unified `AgentSession` Model & Live Steering

Both in-memory (`agent.newSession()`) and persistent (`sessions.open("chat-42")`) conversations return the **exact same `AgentSession` type** — there is no dual wrapper hierarchy to learn.

```java
try (AgentSession session = agent.newSession("chat-42")) {
    // 1. Run a turn
    session.run("List the top 3 performance bottlenecks in our checkout flow.");

    // 2. While a long run is executing on another thread, you can steer or queue follow-ups:
    session.steer("Focus only on PostgreSQL lock contention."); // Interrupts mid-batch between sequential calls / barrier segments
    session.followUp("Now propose index migrations.");          // Queued as the next user turn upon idle

    // 3. Mutate session settings dynamically (automatically persisted when backed by SessionManager)
    session.setModel(strongModel);
    session.setThinkingLevel(ThinkingLevel.HIGH);
    session.setActiveTools(List.of("lookup_query_plan", "explain_sql"));
}
```

---

## 3. Linear Append-Only Journal & Non-Destructive `fork()`

When backed by `SessionManager`, every event is appended linearly as one of six `SessionEntry` records:
`Message` · `Compaction` · `State` · `Checkpoint` · `UsageRecord` · `Unknown` (forward-compatible fallback).

Instead of mutating history in place when a user edits an earlier message or explores an alternative branch, grab a `leafId` and `fork()` a clean new session sharing that prefix:

```java
try (SessionManager sessions = SessionManager.builder(agent, store)
        .maxActiveSessions(1_000) // Opportunistic LRU idle eviction on open/fork
        .build()) {

    AgentSession main = sessions.open("design-1");
    main.run("Draft an authentication architecture.");
    String branchPoint = sessions.leafId("design-1");

    main.run("Proceed with stateful server sessions.");

    // Explore an alternative from branchPoint without mutating design-1:
    try (AgentSession alt = sessions.fork(main, branchPoint, "design-1-jwt")) {
        alt.run("Proceed with short-lived stateless JWTs instead.");
    }

    // Host-driven idle sweep (zero hidden background threads in core):
    sessions.evictIdleOlderThan(Duration.ofMinutes(30));
}
```

---

## 4. Trusted `RunContext` (Why You Should Not Use `ThreadLocal` or LLM Args)

In multi-tenant backends, two classic bugs cause data leaks:
1. **Passing `userId`/`tenantId` as `@Tool` parameters**: Prompt injection can trick the LLM into querying another tenant's ID.
2. **Storing `userId` in `ThreadLocal`**: Parallel tool calls and async `Subagents` hop across Java 21 Virtual Threads, losing `ThreadLocal` values.

`RunContext` solves both cleanly:

```java
// 1. Define keys as static constants:
//    Key.of(...)    -> automatically inherited by parallel tools, agent.asTool(), and async Subagents
//    Key.local(...) -> isolated strictly to the current run (ideal for per-run middleware state)
public static final RunContext.Key<String> TENANT_ID = RunContext.Key.of("tenantId");
public static final RunContext.Key<Long> START_NANOS = RunContext.Key.local("startNanos");

// 2. Seed at request entry (works identically on agent.stream(...) and session.stream(...)):
AgentResponse res = session.stream(userMessage)
        .context(TENANT_ID, authenticatedTenantId)
        .complete();

// 3. Read directly inside any @Tool method or AgentInterceptor:
@Tool(value = "List tenant invoices", readOnly = true)
public List<String> listInvoices(RunContext ctx) {
    String tenantId = Objects.requireNonNull(ctx.get(TENANT_ID), "Unauthenticated call");
    return invoiceRepo.findByTenant(tenantId);
}
```

---

**← Previous:** [Architecture, Modules & Lifecycle](architecture-and-modules.md) · **Next →** [Tools & Progressive Discovery](tools-and-discovery.md)
