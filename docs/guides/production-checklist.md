# Production Readiness Checklist (Observability, Multi-Tenancy & Boundaries)

**English** | [简体中文](production-checklist.zh-CN.md) | [Docs Home](../README.md)

Use this checklist before shipping a `ji-agent` workload to production.

---

## 1. Multi-Tenant & Security Checklist

* [ ] **Share `Agent` as a singleton, isolate mutable state per request**: `Agent` is immutable and thread-safe. Never instantiate a new `HttpClient` per HTTP request.
* [ ] **Pass caller identity via `RunContext`, never as `@Tool` parameters or `ThreadLocal`**: Seed `agent.stream(...).context(TENANT_ID, tenantId)` at your controller/gateway boundary and read `RunContext` inside `@Tool` methods.
* [ ] **Never share `Interceptors.cacheReadOnlyTools(...)` across tenants**: Read-only tool caches key by `(toolName, canonicalArgs)`; instantiate caches per session or include tenant scope.
* [ ] **Confine tenant workspaces**: Use `Workspace tenantWs = baseWs.resolve(tenantId)` (validates `tenantId` against traversal) and keep `ToolsMode.READ_ONLY` + `confine = true` unless command execution runs inside an isolated container `CommandRunner`.
* [ ] **Keep remote MCP servers `UNTRUSTED` by default**: Only enable `withTrustAnnotations(true)` (`ji.mcp.trust-annotations: true`) for first-party MCP servers you own.
* [ ] **Configure hard budgets**: Always set `maxTurns`, `runTimeout`, `maxTotalTokens`, and `maxHandoffs` on `Agent.Builder` (or `ji.agent.*`).

---

## 2. OpenTelemetry & Micrometer Observability

* **Spring Boot 4 (`ji-spring-boot-starter`)**: When `ObservationRegistry` (`spring-boot-starter-actuator` / Micrometer) is on the classpath, `JiAutoConfiguration` automatically registers an `@Order(Ordered.HIGHEST_PRECEDENCE)` observation interceptor for **`ji.agent.run`**, **`ji.agent.model`**, and **`ji.agent.tool`** (disable via `ji.agent.observation.enabled: false`).
* **Custom OpenTelemetry / Metrics Bridge (Any Framework)**: Wrap `Run`, `Model`, and `Tool` in a single `AgentInterceptor` and export `AgentResponse.Metrics` + `usageBreakdown`:

```java
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.ToolResult;

AgentInterceptor telemetry = new AgentInterceptor() {
    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        AgentResponse res = next.proceed(call);
        AgentResponse.Metrics m = res.metrics();
        // Export zero-dependency kernel telemetry:
        //   TTFT (ms):       m.firstTokenMs()
        //   Model / Tool ms: m.modelDurationMs(), m.toolDurationMs()
        //   Tool error rate: m.toolErrors() / m.toolCalls()
        //   KV-cache hit %:  res.cacheHitRate()
        //   Token roll-up:   res.usage().totalTokens(), res.usageBreakdown()
        return res;
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        // Tag child span with call.sessionId(), call.turn(), call.model().info().id()
        return next.proceed(call);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        // Tag child span with call.toolCall().name(), call.toolCall().id(), call.parentToolCallId()
        return next.proceed(call);
    }
};
```

---

## 3. Executor & Context Propagation in Spring

* By default, `Agent` dispatches `completeAsync()` and parallel tool batches onto lightweight **Java 21 Virtual Threads**.
* In Spring Boot 4, `ji.agent.executor-mode` defaults to `auto`: it adopts Boot's `applicationTaskExecutor` when `spring.threads.virtual.enabled=true`, and falls back to a virtual-thread executor otherwise (preventing accidental deadlock on small fixed platform thread pools).
* Even when using the virtual-thread executor (`auto` fallback or `virtual`), `JiAutoConfiguration` automatically wraps any Spring `TaskDecorator` bean (for SLF4J MDC, tracing, or `SecurityContext`) around every virtual-thread task. Set `ji.agent.executor-mode: spring` only if you want `Agent` to run strictly on your own Spring `Executor` bean.

---

## 4. Known Operational Boundaries (`0.5.1`)

* **At-least-once crash recovery**: Resuming an `INTERRUPTED` session replays unpaired top-level tool calls; make side-effecting tools idempotent. Nested `ctx.callTool(...)` does not suspend (returns `ToolResult.error` if a nested tool tries to return `ToolResult.suspended`).
* **Single-host `JsonlSessionStore` locking**: `JsonlSessionStore` uses JVM stripe locks + OS `FileChannel.lock()`. For multi-pod deployments, implement a transactional **[Database / Redis `SessionStore`](custom-session-store.md)**.
* **Pull-based session eviction**: `SessionManager` never spawns hidden background threads; configure `maxActiveSessions(...)` and invoke `sessions.evictIdleOlderThan(...)` from your host scheduler (or `evictIfIdle(id)` per stateless HTTP request).
* **MCP & ACP scope**: `ji-mcp` currently targets MCP **Tools** (`listTools`/`callTool`, pagination, `SESSION`/`STATELESS`); `ji-acp` supports ACP v1 sessions, streaming, diffs, permissions, and client file R/W without server-initiated client terminals.

---

**← Previous:** [Testing, VCR Replay & CI Evaluation](testing-and-eval.md) · **Next →** [Spring Boot `ji.*` Configuration Reference](../reference/spring-properties.md)
