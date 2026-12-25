---
name: ji-agent
description: Integrate the ji-agent Java 21 AI Agent SDK (io.github.bubbletea007:ji-agent-core) into Java 21, Spring Boot 4, or Spring Boot 3.x applications. Use whenever writing or reviewing code that builds ChatModel providers, @Tool / AgentTool definitions, SSE streaming endpoints, RunContext multi-tenant auth propagation, custom database/Redis SessionStore persistence, Approval.durable() human-in-the-loop workflows, Skills, CodeMode, MCP, ACP, or ji-eval tests.
license: MIT
compatibility: Requires Java 21+ (and Spring Boot 4.2+ only when using ji-spring-boot-starter).
---

# Integrating `ji-agent` (Java 21 AI Agent SDK)

Follow these exact API contracts and patterns when generating or reviewing application code built on `ji-agent` (`0.6.0`).

## 1. Dependencies & Compiler Requirements

Import `ji-bom` and add only the modules required by the application:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.6.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

* **`ji-agent-core`** (required): `Models`, `ChatModel`, `Agent`, `AgentSession`, `RunContext`, `Approval`, `SessionManager`, `SessionStore`, `Interceptors`, `Compactor`, `ToolSearch`, `Subagents`. Sole runtime dependency: Jackson 3 (`tools.jackson.core:jackson-databind`).
* **`ji-spring-boot-starter`**: **Spring Boot 4.2+ only**. On **Spring Boot 3.x**, Quarkus, or Micronaut, depend on `ji-agent-core` directly (Jackson 3 `tools.jackson.*` coexists cleanly alongside Jackson 2 `com.fasterxml.jackson.*`) and declare `@Bean ChatModel` + `@Bean Agent` manually.
* **Optional star add-ons** (zero cross-dependencies; or pull `ji-workspace` and `ji-skills` together via the zero-source **`ji-agent`** umbrella): `ji-workspace` (`Workspace`, `StandardTools`, `CommandRunner`, `SandboxPolicy`, `JsonlSessionStore`), `ji-skills` (`Skills`, `Skill`, `SkillSources`, backed by `snakeyaml-engine`), `ji-codemode` (`CodeMode`, `CodeSandbox`), `ji-mcp` (`McpPlugin`), `ji-acp` (`AcpServer`), `ji-eval` (`MockChatModel`, `Vcr`, `SessionReplay`, `Eval`, `Grader`).
* **`-parameters` flag**: Any non-Spring-Boot build declaring `@Tool` methods with parameters MUST enable `<parameters>true</parameters>` on `maven-compiler-plugin` (or `-parameters` in Gradle), otherwise `AgentTools` fails fast with `JiException(INVALID_CONFIG)`. Programmatic `AgentTool.of(name, desc, MyRecord.class, (in, ctx) -> ...)` does not require `-parameters`.

## 2. Core Patterns & Anti-Hallucination Rules

### Building Models (`io.github.bubbletea007.ji.ai.Models`)

```java
// Official hosts (auto-read OPENAI_API_KEY / ANTHROPIC_API_KEY / GEMINI_API_KEY):
ChatModel gpt = Models.openai("gpt-6.2-sol").build();
ChatModel claude = Models.anthropic("claude-sonnet-5-5").build();
ChatModel gemini = Models.gemini("gemini-4-neon").build();

// OpenAI-compatible vendors (DeepSeek, Qwen 3.8, GLM-5.3, Kimi K3.1, Ollama — NEVER falls back to OPENAI_API_KEY):
ChatModel deepseek = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .build()
        .withRetry(2)
        .withFallback(gpt);
```

* Custom `HttpClient` passed to `.httpClient(client)` MUST configure `HttpClient.Redirect.NEVER`.

### Tools & Trusted `RunContext` (Never Use `ThreadLocal` or LLM Tool Args for Auth!)

```java
public static final RunContext.Key<String> USER_ID = RunContext.Key.of("userId");

public final class OrderTools {
    @Tool(value = "Look up an order for the current user", readOnly = true)
    public String lookupOrder(@Description("Order ID") String orderId, RunContext ctx) {
        // NOTE: ctx.get(KEY) returns T (nullable), NOT Optional<T>!
        String userId = Objects.requireNonNull(ctx.get(USER_ID), "Unauthenticated");
        return "Order " + orderId + " (owner=" + userId + "): PAID";
    }

    @Tool(value = "Refund a duplicate charge", destructive = true)
    public String refundOrder(@Description("Order ID") String orderId) {
        return "Refunded " + orderId;
    }
}
```

Seed `RunContext` per request and share `Agent` as an immutable singleton:

```java
Agent agent = Agent.builder(deepseek)
        .systemPrompt("You are a billing assistant.")
        .toolsFrom(new OrderTools()) // Also works on Spring CGLIB/JDK AOP proxy beans
        .maxTurns(15)
        .runTimeout(Duration.ofSeconds(60))
        .build();

AgentResponse res = agent.stream("Check order ORD-42")
        .context(USER_ID, authenticatedUserId)
        .onText(System.out::print)
        .complete();
```

### Type-Safe Structured Output

```java
record AuditVerdict(boolean approved, String summary, List<String> risks) {}

AuditVerdict verdict = agent.run("Audit this SQL...", AuditVerdict.class).value();
```

### Durable Multi-Pod Sessions & Human-in-the-Loop Approvals

1. Implement `SessionStore` for PostgreSQL/MySQL/Redis using `SessionHeader.toJson()` / `SessionHeader.fromJson(json)` and `SessionEntry.toJson()` / `SessionEntry.fromJson(json)`. Override `supportsConditionalAppend()` (`return true`) and atomic `appendIfLeaf(sessionId, expectedLeafId, entries)`.
2. Attach `Approval.durable().forDestructive().build()` to `Agent.Builder`.
3. Check `res.isSuspended()` and resume via `AgentSession.ResumeInput` (note nested class `AgentSession.ResumeInput`):

```java
AgentSession session = sessions.open(sessionId);
AgentResponse r1 = session.run(userPrompt);
if (r1.isSuspended()) {
    List<AgentSession.PendingToolCall> pending =
            session.pendingExecution().orElseThrow().toolCalls();
    sessions.evictIfIdle(sessionId);
    // Return pending.getFirst().toolCallId(), toolName(), arguments() to frontend...
}

// Later, on any pod handling POST /approve:
AgentSession resumed = sessions.open(sessionId);
AgentResponse r2 = resumed.resume(AgentSession.ResumeInput.approve(toolCallId))
        .complete();
// Or: .deny(toolCallId, reason) / .denyAndTerminate(toolCallId, reason) / .decisions(map) / .toolResults(list)
```

## 3. Common Mistakes to Avoid

1. Do **not** import Jackson 2 (`com.fasterxml.jackson.databind.*`) expecting `ji-agent` types to use it; `ji-agent` hides Jackson 3 (`tools.jackson.*`) completely behind its own domain APIs (`JsonCodec`, `SessionEntry.toJson()`).
2. Do **not** instantiate `Agent` or `ChatModel` per HTTP request — both are immutable, thread-safe singletons. Use `agent.stream(...).context(...)` for per-request context or `agent.toBuilder()` for lightweight per-request overrides.
3. Do **not** write `new ResumeInput(...)` unqualified — it is `new AgentSession.ResumeInput(...)`.
4. Do **not** treat `Workspace.withConfine(true)` as a sandbox for `bash` — `confine` restricts file tools only; untrusted `bash` requires a container/MicroVM `CommandRunner` + `SandboxPolicy`.
