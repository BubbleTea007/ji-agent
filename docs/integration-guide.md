# ji-agent Integration Guide

**English** | [简体中文](integration-guide.zh-CN.md) | [Back to README](../README.md)

> The agent execution loop, append-only JSONL sessions, non-destructive compaction, and composable interceptor architecture of `ji-agent` are inspired by [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi). Every API, configuration property, and behavior documented below corresponds strictly to the current implementation in this repository.

---

## Table of Contents

1. [Requirements & Module Selection](#1-requirements--module-selection)
2. [Maven Dependencies](#2-maven-dependencies)
3. [Models & Resilient Routing (`ji.ai`)](#3-models--resilient-routing-jiai)
4. [Building Agents, Tools & Structured Outputs (`ji.core`)](#4-building-agents-tools--structured-outputs-jicore)
5. [Streaming Events, Cancellation & Guardrails](#5-streaming-events-cancellation--guardrails)
6. [Lifecycle Interceptors & Human-in-the-Loop Approvals (`AgentInterceptor` & `Approval`)](#6-lifecycle-interceptors--human-in-the-loop-approvals-agentinterceptor--approval)
7. [Multi-Turn Sessions, Append-Only Persistence & Compaction (`AgentSession` & `ji.session`)](#7-multi-turn-sessions-append-only-persistence--compaction-agentsession--jisession)
8. [Workspace, Skills, Code Mode, MCP, ACP & Eval (`ji-agent`, `ji-codemode`, `ji-mcp`, `ji-acp`, `ji-eval`)](#8-workspace-skills-code-mode-mcp-acp--eval-ji-agent-ji-codemode-ji-mcp-ji-acp-ji-eval)
9. [Spring Boot 4 Auto-Configuration (`ji-spring-boot-starter`)](#9-spring-boot-4-auto-configuration-ji-spring-boot-starter)
10. [Error Codes (`JiException`) & Enforced Architecture Boundaries](#10-error-codes-jiexception--enforced-architecture-boundaries)
11. [Production Observability & Multi-Tenant Security](#11-production-observability--multi-tenant-security)

---

## 1. Requirements & Module Selection

* **JDK**: Java 21+
* **Spring Boot** (only when using the starter): Spring Boot 4.x (aligned to `4.2.0`)

| Use Case | Module(s) to Add |
|---|---|
| Pure in-memory / server-side agent with zero file or process I/O (including `ji.middleware` `Interceptors`, `Compactor`, `ToolSearch`, `Skills`, `Subagents`, `SignalBus`) | `ji-agent-core` |
| Path-confined workspace file tools (`read`/`write`/`edit`/`ls`/`find`/`grep`) + opt-in non-OS-sandboxed `bash`, `AGENTS.md`/`.agents/skills` discovery (`SkillSources`), JSONL persistence | `ji-agent` (transitively brings in `ji-agent-core`) |
| Sandboxed ES2024 programmatic tool calling (`CodeMode`, `CodeSandbox`, concurrent `Promise.all`) | `ji-codemode` (depends on `ji-agent-core` and GraalJS Community 25.6+ MIT/UPL-1.0) |
| Connecting to MCP servers | `ji-mcp` (depends on `ji-agent-core` and official `io.modelcontextprotocol.sdk:mcp`) |
| Exposing an agent to JetBrains IDEs / Zed over ACP v1 | `ji-acp` (depends only on `ji-agent-core`; zero extra runtime dependencies) |
| Testing, VCR JSONL replay & CI agent evaluation | `ji-eval` (depends only on `ji-agent-core`; zero JUnit or third-party dependencies) |
| Spring Boot 4 auto-configuration | `ji-spring-boot-starter` (add `ji-agent` explicitly for `Workspace`/`JsonlSessionStore` and `ji-mcp` for declarative MCP; configuring them without the corresponding module fails fast at startup) |

Strict cycle-free package layering (enforced by ArchUnit):
* `ji.ai`: stateless `ChatModel` HTTP/2 SSE providers, protocols, `Chain`, `Schema`, `AssistantEvent`, `CancellationToken`, `JiException`.
* `ji.core`: immutable `Agent`, `AgentSession` (with native sticky `Handoff` and symmetric durable `resume()` / `resume(ResumeInput)`), `RunContext`, `AgentTool`, `AgentInterceptor`, `Approval`, `SessionCheckpoint`.
* `ji.middleware`: built-in middleware built strictly on `ji.ai` + `ji.core` public APIs (`Interceptors`, `Compactor`, `ToolSearch`, `Skills`, `Subagents`, `SignalBus`).
* `ji.session`: linear append-only `SessionManager`, `SessionStore`, `SessionHeader`, `SessionEntry` (6 variants), `SessionEvent`, and prefix `fork()`.
* `ji.agent`: `Workspace`, `StandardTools`, `SkillSources`, `CommandRunner`, `SandboxPolicy`, `JsonlSessionStore`.
* `ji.codemode`: sandboxed ES2024 programmatic tool calling (`CodeMode`, `CodeSandbox`).
* `ji.mcp`: standalone MCP client module (`McpPlugin`, `McpConnection`).
* `ji.acp`: zero-extra-dependency ACP v1 NDJSON JSON-RPC 2.0 server (`AcpServer`, `AcpClient`, `AcpSessionFactory`).
* `ji.eval`: zero-extra-dependency testing & evaluation (`MockChatModel`, `Vcr`, `RecordingChatModel`, `RecordingTools`, `Grader`, `Eval`).
* `ji.spring`: Spring Boot 4 auto-configuration, `ModelsBuilderCustomizer`, prototype `Agent.Builder`, `AgentBuilderCustomizer`, `SessionManagerBuilderCustomizer`, zero-extra-dep Micrometer `Observation` interceptor, and `@ConfigurationProperties`.

---

## 2. Maven Dependencies

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.5.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <!-- Required: core runtime (single runtime dependency: tools.jackson.core:jackson-databind 3.x) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- Optional: Workspace tools, SkillSources & JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- Optional: Sandboxed Code Mode (GraalJS Community + Virtual Threads) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-codemode</artifactId>
  </dependency>

  <!-- Optional: standalone MCP client bridge (brings in official io.modelcontextprotocol.sdk:mcp) -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- Optional: Agent Client Protocol (ACP v1) IDE stdio server -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- Optional: agent testing, VCR JSONL replay & CI evaluation suites -->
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

## 3. Models & Resilient Routing (`ji.ai`)

### 3.1 OpenAI, Anthropic, Google Gemini & OpenAI-Compatible Endpoints

`Models` uses JDK 21's `java.net.http.HttpClient` over HTTP/2 SSE directly with zero vendor AI SDKs.

```java
// 1) OpenAI (defaults to Responses API on the official host; falls back to OPENAI_API_KEY)
ChatModel gpt = Models.openai("gpt-6.2-sol").build();

// 2) OpenAI flagship (explicit apiMode optional: RESPONSES default on official host, CHAT_COMPLETIONS on compatible hosts)
ChatModel astra = Models.openai("gpt-6.3-astra")
        .apiMode(Models.ApiMode.RESPONSES)
        .build();

// 3) Anthropic Messages API (falls back to ANTHROPIC_API_KEY; adaptive thinking + top-level automatic caching)
ChatModel claude = Models.anthropic("claude-sonnet-5-5")
        .extraBody("cache_control", Map.of("type", "ephemeral", "ttl", "1h")) // optional override (default: 5m ephemeral)
        .build();

// 4) Google Gemini REST streaming API (falls back to GEMINI_API_KEY;
//    supports thinkingLevel + thoughtSignature and standard JSON Schema)
ChatModel gemini = Models.gemini("gemini-4-neon").build();

// 5) OpenAI-compatible vendors (Chat Completions by default; automatically replays reasoning_content when streamed;
//    pass vendor-specific top-level fields via extraBody, or dynamic per-request transforms via HttpInterceptor)
ChatModel deepseek = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .timeouts(Timeouts.defaults().withTtfb(Duration.ofSeconds(30)).withIdle(Duration.ofSeconds(60)))
        .build();
```

`Models.Builder` also supports `.apiKeySupplier(Supplier<String>)`, `.httpProxy("http://host:port")`, `.httpClient(HttpClient)` (caller-managed enterprise TLS/mTLS, custom executor or proxy), `.defaultMaxTokens(...)`, `.contextWindow(...)`, `.extraBody(key, value)` (model-level top-level JSON fields merged beneath per-request `ChatOptions.Builder.extraBody(...)`), and `.interceptor(HttpInterceptor)`. A custom `HttpClient` is mutually exclusive with `httpProxy(...)`, must use `HttpClient.Redirect.NEVER`, and is never closed by `ji-agent`:

```java
HttpClient mtls = HttpClient.newBuilder()
        .sslContext(mtlsContext)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
ChatModel enterprise = Models.compatible("corp", "https://gateway.example.com/v1", "my-model")
        .httpClient(mtls)
        .build();
```

### 3.2 Transport Interception via `HttpInterceptor`

`HttpInterceptor` wraps the entire HTTP + SSE call stack. Auth header validation runs *after* interceptors execute, allowing dynamic token headers or custom request-body fields:

```java
ChatModel model = Models.compatible("corp-gateway", "https://gateway.example.com/v1", "my-model")
        .interceptor(HttpInterceptor.beforeRequest(call -> call
                .withHeader("Authorization", "Bearer " + fetchDynamicToken())
                .withBody("trace_id", call.request().sessionId())
                .onResponse((status, headers) -> {/* observe HTTP status and headers */})
                .onSseEvent((eventType, data) -> {/* observe raw SSE frames */})))
        .build();
```

### 3.3 Stream-Safe Retry, Fallback & Routing

Retries and fallbacks only trigger before any `AssistantEvent` delta has been emitted to the caller:

```java
// Up to 2 stream-safe retries with exponential backoff (honoring capped Retry-After), plus ordered fallback chain
ChatModel resilient = primary
        .withRetry(RetryPolicy.of(2))
        .withFallback(backupA, backupB);

// Dynamic per-request routing
ChatModel router = ChatModel.dynamic(primary.info(), req ->
        req.prompt().messages().size() > 10 ? strongModel : fastModel);

// Lookup registry keyed by canonical provider/modelId (used by SessionManager to restore model state)
ModelRegistry registry = ModelRegistry.of(primary, backup, fastModel);
```

---

## 4. Building Agents, Tools & Structured Outputs (`ji.core`)

`Agent` is an **immutable, thread-safe** blueprint safe to share across concurrent requests.

### 4.1 Declarative `@Tool` Binding

Supports primitives, enums, `Optional<T>`, `List<T>`, `Map<String, T>`, Java `record`s, and automatic injection of `AgentTool.Context` (exposing `ctx.cancellation()`, `ctx.emitProgress(...)`, and `ctx.callTool(...)`). Resolves annotations across CGLIB and JDK dynamic proxies:

```java
public final class OrderTools {
    @Tool(
            value = "Fetch order details",
            readOnly = true,
            idempotent = true,
            promptGuidelines = {"Validate the orderId format before calling"})
    public String getOrder(
            @Description("Order identifier") String orderId,
            Optional<Boolean> includeItems,
            AgentTool.Context ctx) {
        ctx.emitProgress("Looking up order " + orderId);
        return "order=" + orderId + ", items=" + includeItems.orElse(false);
    }
}

Agent agent = Agent.builder(model)
        .systemPrompt("You are an order support assistant.")
        .toolsFrom(new OrderTools())
        .build();
```

> **Compiler requirement (`-parameters`)**: `@Tool` reads method parameter names via Java reflection (`Parameter#getName()`), so classes declaring `@Tool` methods with parameters must be compiled with `-parameters` (otherwise `AgentTools` fails fast with `JiException(INVALID_CONFIG)` instead of silently emitting `arg0`/`arg1`).
> * **Spring Boot** (`spring-boot-starter-parent` / `org.springframework.boot` Gradle plugin) enables `-parameters` automatically.
> * **Plain Maven**: add `<parameters>true</parameters>` to `maven-compiler-plugin`.
> * **Plain Gradle**: add `tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-parameters") }`.
> * **Manual `javac`**: pass `javac -parameters`.
> * Prefer not to depend on `-parameters`? Use programmatic `AgentTool.of(name, desc, InputRecord.class, ...)` — Java `record` component names are always preserved in bytecode.

### 4.2 Programmatic `AgentTool`, Exposure & Nested Tool Calls

```java
record CalcInput(@Description("Left operand") int a, @Description("Right operand") int b) {}

AgentTool<CalcInput> addTool = AgentTool.of(
                "add",
                "Add two integers",
                CalcInput.class,
                (input, ctx) -> ToolResult.text(String.valueOf(input.a() + input.b())))
        .readOnly();
```

* **Annotations (`AgentTool.Annotations`)**: `.readOnly()`, `.destructive()`, `.withMetadata(...)`, consumed by `Approval` policies.
* **Trusted annotations**: local `.readOnly()` / `.destructive()` / `.withMetadata(...)` are the single source of truth for approval, caching, guard exemptions, and per-tool scheduling. Remote MCP tools default to `Annotations.UNTRUSTED` (not read-only, destructive, not idempotent, open-world) unless a trusted server opts in via `McpPlugin.withTrustAnnotations(true)` or `withAnnotationsMapper(...)` (see §8.2).
* **Concurrency (`AgentTool.ToolConcurrency`)**: `AUTO` (default) runs destructive tools sequentially and others in parallel; `PARALLEL` explicitly overrides the destructive default; `SEQUENTIAL` forces a barrier. Declarative tools can use `@Tool(concurrency = AgentTool.ToolConcurrency.PARALLEL)`.
* **Exposure (`AgentTool.Exposure`)**:
  * `DIRECT` (default): declared to the model and callable via nested `ctx.callTool(name, args)`.
  * `MODEL_ONLY`: declared to the model, blocked from nested `ctx.callTool(...)`.
  * `DEFERRED`: omitted from default model declarations, callable via `ctx.callTool(...)` or enabled via `session.setActiveTools(...)`.
  * `HIDDEN`: neither declared nor callable.
* **Nested calls**: `ctx.callTool("other_tool", Map.of(...))` (or `ctx.callTool(name, args, scopedCancel)` to attach a tighter per-call/sandbox timeout linked to the parent token) routes through argument validation, interceptors, and events (max nesting depth 16), tagging events with `parentToolCallId`.

### 4.3 Multi-Agent Composition: Sync Subagents (`agent.asTool`), Peer Handoffs (`Handoff`) & Async Background `Subagents`

Choose the topology that matches your workflow:
* **`agent.asTool(...)`** (`ji.core`): synchronous single-shot RPC — parent blocks until the child finishes.
* **`Handoff.to(...)`** (`ji.core`): peer control transfer on the **same** conversation history (triage → specialist).
* **`Subagents`** (`ji.middleware`): asynchronous Virtual-Thread fork-join — spawn multiple specialists in parallel, poll, race (`ANY`) or join (`ALL`), continue completed subagent sessions, and auto-cancel orphans when the parent run exits.

1. **Sync subagent delegation (`agent.asTool(...)`)**: exposes any `Agent` as an isolated `AgentTool` on another `Agent`, propagating `CancellationToken`, `parentToolCallId`, and rolling up `Usage`:

```java
Agent researcher = Agent.builder(fastModel)
        .systemPrompt("You research and summarize findings concisely.")
        .build();

Agent lead = Agent.builder(strongModel)
        .tool(researcher.asTool("research", "Delegate research to an isolated subagent"))
        .build();
```

2. **Peer control transfer (`Handoff`)**: transfers control directly to a specialist `Agent` on the **same shared conversation history** (supporting cyclic `A <-> B` graphs via `Supplier<Agent>`, optional `inputFilter`, `maxHandoffs` loop protection, and sticky multi-turn sessions):

```java
Agent billing = Agent.builder(strongModel).systemPrompt("Billing specialist").build();
Agent triage = Agent.builder(fastModel)
        .systemPrompt("Route billing requests to the billing specialist.")
        .tool(Handoff.to("transfer_to_billing", "Transfer control to billing specialist", billing))
        .maxHandoffs(5)
        .build();

try (AgentSession session = triage.newSession()) {
    session.run("My invoice #42 was charged twice"); // triage hands off -> billing responds
    // session.agent() is now billing; subsequent turns route directly to billing
    session.run("Here is my receipt.");
}
```

3. **Async background subagents (`Subagents` plugin)**: zero-dependency structured concurrency in `ji.middleware` exposing four fixed tools (`spawn_agent`, `await_agent`, `poll_agents`, `cancel_agent`) with concurrency/spawn caps, multi-turn continuation via `task_id`, single-count token usage roll-up, and guaranteed child cancellation/cleanup when the parent run finishes or cancels:

```java
Subagents subagents = Subagents.builder()
        .agent("researcher", "Parallel codebase exploration", researcher)
        .agent("reviewer", "Deep Java 21 safety & concurrency review", reviewer)
        .maxConcurrent(4)
        .maxTotalSpawns(16)
        .defaultSubagentTimeout(Duration.ofMinutes(2))
        .build();

Agent coordinator = Agent.builder(strongModel)
        .plugin(subagents)
        .build();
```

### 4.4 Structured Outputs (`Class<T>` & `TypeToken<T>`)

Supports `Agent.OutputMode.AUTO` (prefers native JSON Schema when no tools are active, synthetic tool capture otherwise), `NATIVE`, and `FINAL_TOOL`:

```java
@Description("Code review verdict")
record ReviewReport(boolean approved, String summary, Optional<List<String>> issues) {}

AgentResponse.Structured<ReviewReport> res = agent.run("Review this diff", ReviewReport.class);
ReviewReport report = res.value();

// Generic types via TypeToken
AgentResponse.Structured<List<ReviewReport>> listRes = agent.run(
        "Return a list of findings",
        new TypeToken<List<ReviewReport>>() {},
        Agent.OutputMode.AUTO);
```

### 4.5 Multimodal Input (Images, PDFs & Documents)

`Content` supports inline bytes, base64, `data:` URIs, and remote URLs (`http/https/gs`) uniformly across OpenAI (Responses & Chat), Anthropic, and Gemini — auto-detecting PNG/JPEG/GIF/WebP/`%PDF-` magic bytes, `data:` headers, and common extensions so `mimeType` can be omitted in almost all cases:

```java
Message userMsg = Message.user(List.of(
        Content.text("Audit this invoice and receipt"),
        Content.pdf(pdfBytes, "invoice.pdf"),                 // application/pdf
        Content.pdf("https://cdn.example.com/contract.pdf"),  // URL PDF (auto filename)
        Content.image(pngBytes),                              // auto image/png via magic bytes
        Content.image("https://cdn.example.com/receipt.png"), // URL image
        Content.document(csvBytes, "ledger.csv")));           // auto text/csv via extension
AgentResponse resp = agent.run(List.of(userMsg));
```

For uncommon formats where MIME type cannot be inferred, pass it explicitly (`Content.image(bytes, "image/avif")`, `Content.document(bytes, "application/custom", "file.bin")`).

---

## 5. Streaming Events, Cancellation & Guardrails

### 5.1 Fluent Streaming & Async Execution

```java
CancellationToken cancel = new CancellationToken();
RunContext.Key<String> TENANT_ID = RunContext.Key.of("tenantId"); // inheritable across tools & subagents
RunContext.Key<String> LOCAL_TAG = RunContext.Key.local("local"); // strictly scoped to one run

AgentResponse response = agent.stream("Analyze the architecture")
        .context(TENANT_ID, "acme")
        .onText(System.out::print)
        .onThinking(chunk -> System.out.print("[thinking] " + chunk))
        .onToolCall(tc -> System.out.println("\n[call] " + tc.name()))
        .onToolResult((tc, result) -> System.out.println("[done] " + tc.name() + " err=" + result.isError()))
        .cancellation(cancel)
        .options(ChatOptions.builder().temperature(0.2).build())
        .tools(extraOneShotTool)
        .interceptor(extraOneShotInterceptor)
        .complete();

// Runs on a virtual thread; future.cancel(true) cancels the linked CancellationToken
CompletableFuture<AgentResponse> future = agent.stream("Background task").completeAsync();
```

> **Trusted per-run `RunContext`**: Never pass caller identity (`tenantId`, `userId`, auth principal) as LLM tool arguments or rely on `ThreadLocal` across parallel virtual-thread tools. Seed trusted attributes via `AgentStream.context(key, value)` — they propagate automatically into `@Tool` methods (declaring either `RunContext` or `AgentTool.Context`), `Agent.asTool(...)`, and async `Subagents`, while `RunContext.Key.local(...)` keeps middleware-internal state strictly isolated to a single run.

> **Executor, diagnostics & cancellation subscriptions**: `Agent.Builder.executor(Executor)` (default: a virtual-thread executor) backs `completeAsync()` as well as parallel tool execution — in Spring, supply a context-propagating `TaskExecutor` to preserve MDC, `SecurityContext`, and Micrometer Observation context across async boundaries. Spring Boot 4 `ji.agent.executor-mode` defaults to `auto`, which uses Boot's `applicationTaskExecutor` only when `spring.threads.virtual.enabled=true`; applications that rely on a `TaskDecorator` for context propagation without virtual threads should set `executor-mode: spring` explicitly (AUTO deliberately does not adopt arbitrary bounded Executors). `Agent.Builder.onError(Consumer<Throwable>)` receives exceptions thrown by fault-isolated event listeners/observers (default: no-op) so production failures stay diagnosable without a logging framework in core. `CancellationToken.onCancel(...)` returns a `CancellationToken.Subscription`; close it (try-with-resources) to unregister the listener.

### 5.2 Guardrails, ToolSearch & Kernel Metrics

```java
Agent agent = Agent.builder(model)
        .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL) // default; destructive tools still form sequential barriers
        .plugin(ToolSearch.of(manyMcpTools))                 // mounts catalog as DEFERRED + fixed search_tools/invoke_tool (KV-cache stable)
        .maxTurns(20)                                        // 0 = unlimited
        .runTimeout(Duration.ofSeconds(60))                  // per-run wall-clock timeout
        .maxTotalTokens(100_000)                             // throws BUDGET_EXCEEDED when exceeded
        .onEvent(event -> {
            // Fault-isolated global listener covering AgentStart, TurnStart, MessageStart,
            // MessageUpdate (delta-only), MessageEnd, ToolExecutionStart, ToolExecutionProgress,
            // ToolExecutionEnd, TurnEnd, AgentEnd, and AgentFailed
        })
        .build();

AgentResponse res = agent.run("Analyze the incident");
AgentResponse.Metrics m = res.metrics(); // firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors
double cacheHitRate = res.cacheHitRate();

// Derive an immutable variant from a shared singleton Agent via toBuilder()
Agent fastVariant = agent.toBuilder().model(fastModel).removeTool("bash").maxTurns(5).build();
```

> **Runtime performance & accuracy guarantees**:
> * `JsonCodec` enforces deterministic sorted map keys across all outbound provider payloads, `loopGuard` keys, and VCR fingerprints; OpenAI Responses places system instructions as the leading `developer` message for prefix cache hits; `AnthropicProtocol` enables top-level automatic `cache_control` by default (overridable via `extraBody`, e.g. `ttl: "1h"`).
> * Under `ToolExecutionMode.PARALLEL`, non-destructive tools run concurrently via the configured `Executor` (virtual threads by default), while destructive or explicitly `.sequential()` tools form a read-after-write barrier. `ToolConcurrency.PARALLEL` can explicitly override a destructive tool when safe. Mixed batches use segmented barrier scheduling instead of degrading the entire batch to sequential.
> * `ToolSearch` ranks deferred tools with zero-dependency camelCase/snake_case + CJK bigram tokenization and BM25 IDF scoring (plus an optional pluggable `ToolSearch.Retriever`).
> * `Schema.validateToolArguments` applies lossless scalar coercion (`"42"` → `42L`, `"3.5"` → `3.5`, `"true"` → `true`) before validation, and unknown tool calls suggest closest visible names via edit distance (`Did you mean: "..."?`).
> * Model-supplied regexes in `grep` and `Schema` pattern validation run through `BoundedRegex`: pattern length capped at 2,048 chars and a 250 ms per-line deadline, so catastrophic backtracking fails fast (tool error / validation timeout) instead of pinning a thread. Apply the same treatment to any regex built from untrusted input.
> * By default `thinkingLevel` is `null` (preserving each model's native default). Set `.thinkingLevel(ThinkingLevel.LOW / MEDIUM / HIGH / MAX / OFF)` explicitly to override.

---

## 6. Lifecycle Interceptors & Human-in-the-Loop Approvals (`AgentInterceptor` & `Approval`)

### 6.1 Four-Stage Stack-Scoped Interceptors (`AgentInterceptor` & `Interceptors`)

Execution flows through four symmetric around-interception stages: `interceptRun → interceptTurn → interceptModel → interceptTool`. Built-in production middleware is collected in `Interceptors`; the `aroundRun`/`aroundTurn`/`aroundModel`/`aroundTool` factories and the default hooks are the complete interceptor contract.

```java
// 1) Ephemeral dynamic tail context (preserves static systemPrompt KV-cache & does not pollute history)
AgentInterceptor dynamicCtx = Interceptors.dynamicContext(call ->
        "Current UTC time: " + Instant.now() + " | Turn: " + call.turn());

// 2) Parallel input guardrail with side-effect barrier (zero latency on safe inputs, trips with GUARDRAIL)
AgentInterceptor inputGuard = Interceptors.parallelGuard(call ->
        call.inputMessages().toString().contains("DROP TABLE") ? "Blocked unsafe SQL request" : null);

// 3) Output offloading/truncation, session-scoped read-only tool TTL cache, FSM prerequisite policy, loop guard
AgentInterceptor guardrails = Interceptors.offloadToolOutput(32_000, (call, fullText) -> artifactStore.put(fullText))
        // Or workspace.offloadToolOutput(32_000) when using ji-agent Workspace (.ji/artifacts/<tool>-<id>.txt)
        // Or Interceptors.truncateToolOutput(32_000) for in-memory head+tail truncation
        .andThen(Interceptors.cacheReadOnlyTools(Duration.ofSeconds(30), 128))
        .andThen(Interceptors.requireBefore("refund", "lookup_order")) // or Interceptors.toolPolicy(...)
        .andThen(Interceptors.loopGuard(3))
        .andThen(AgentInterceptor.guardTool(call ->
                "bash".equals(call.toolCall().name()) && String.valueOf(call.arguments().get("command")).contains("rm -rf")
                        ? ToolResult.error("Destructive rm -rf command is blocked")
                        : null));

// 4) Graceful budget soft-landing, Gather->Act->Verify finish gate, concurrency cap & model escalation
AgentInterceptor budgetAndRouting = Interceptors.softLanding(15, Duration.ofSeconds(45))
        .andThen(Interceptors.verifyBeforeFinish(2, outcome -> checkTestsPass(outcome)))
        .andThen(Interceptors.limitToolConcurrency(8))
        .andThen(Interceptors.escalateModel(strongModel, 2));

Agent agent = Agent.builder(fastModel)
        .interceptor(dynamicCtx.andThen(inputGuard).andThen(guardrails).andThen(budgetAndRouting))
        .build();
```

### 6.2 Human-in-the-Loop Approvals (`Approval` + `SignalBus`)

`Approval` implements `AgentInterceptor` and can be attached globally on `Agent.Builder` or per run via `stream(...).interceptor(approval)`:

```java
SignalBus bus = new SignalBus();

Approval approval = Approval.builder(
                bus.approvalHandler(
                        req -> {
                            // Forward req.requestId(), req.toolName(), req.arguments(), req.annotations()
                            // to your UI or approval workflow
                        },
                        Duration.ofMinutes(5)))
        .forDestructive() // or .skipReadOnly() / .forTools("bash", "write") / .when(predicate); omit to match all tools
        .build();

// Deliver the human decision from another thread (race-free regardless of await/deliver ordering):
bus.decideApproval(requestId, Approval.Decision.approved());
// Or approve with rewritten args: Approval.Decision.approvedWithArguments(modifiedArgs)
// Or deny and let the model adapt: Approval.Decision.denied("Invalid arguments")
// Or deny and immediately terminate the run: Approval.Decision.deniedAndTerminate("Operation aborted")
```

### 6.3 Durable Suspend / Resume (`SessionCheckpoint`)

For long-running approvals or external client tools, use the value-driven suspension path instead of blocking a virtual thread. `Approval.durable()` and `Interceptors.suspendOn(...)` return `ToolResult.suspended(...)` when a decision is missing; the tool call stays unpaired in the session log and the run ends with `AgentResponse.isSuspended()`:

```java
Agent agent = Agent.builder(model)
        .tool(workspaceTool)
        .interceptor(Approval.durable().forTools("bash", "write").build())
        .build();

SessionStore store = new JsonlSessionStore(Path.of("./sessions"));
try (SessionManager sessions = SessionManager.builder(agent, store).build()) {
    AgentSession session = sessions.open("deploy-1");
    AgentResponse response = session.run("Apply the migration");
    if (response.isSuspended()) {
        AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
        // pending.phase() == SUSPENDED; pending.toolCalls() lists the pending tool call IDs/args
        sessions.evictIfIdle("deploy-1"); // release the pod; the checkpoint stays durable

        // Later, from any pod sharing the same SessionStore:
        AgentSession resumed = sessions.open("deploy-1");
        resumed.resume(new ResumeInput(
                        List.of(), // externally completed ToolResults, if any
                        Map.of(pending.toolCalls().get(0).toolCallId(),
                                Approval.Decision.approved())))
                .complete();
    }
}
```

Recovery contract:

* `run()/stream()` fail fast with `JiException(SESSION)` while a session is `SUSPENDED` or `INTERRUPTED` (e.g., unpaired tool call, unsettled termination, or pending handoff).
* `resume(ResumeInput)` resumes a `SUSPENDED` session by atomically appending `CLAIMED` plus any external `ToolResult`s via `SessionStore.appendIfLeaf(...)`.
* `resume()` handles normal continuation when `IDLE` as well as crash recovery when `INTERRUPTED` (re-running unpaired tool calls at-least-once or finishing a pending handoff/termination); calling zero-arg `resume()` on a `SUSPENDED` session fails fast so caller decisions are never bypassed.
* External tools can return `ToolResult.suspended(...)` directly; the client result is supplied in `ResumeInput.toolResults()` and is not re-executed.
* `AgentResponse.isSuspended()` plus `pendingExecution()` is the supported status surface; `pendingExecution()` reports `SUSPENDED` / `INTERRUPTED` states without faking the underlying provider `StopReason`.

---

## 7. Multi-Turn Sessions, Append-Only Persistence & Compaction (`AgentSession` & `ji.session`)

### 7.1 Stateful Sessions & Live Steering

```java
try (AgentSession session = agent.newSession("chat-1")) {
    session.run("List the core modules.");

    // From another thread while running:
    session.steer("Focus only on ji-agent-core.");        // interrupts after current tool batch
    session.followUp("Then summarize open risks.");       // runs once the main loop would stop

    // Dynamically update session state (persisted when backed by SessionManager)
    session.setModel(strongModel);
    session.setThinkingLevel(ThinkingLevel.HIGH);
    session.setSystemPrompt("Updated system prompt");
    session.setActiveTools(List.of("read", "grep"));

    session.abort();
    session.waitForIdle();
}
```

### 7.2 Linear Append-Only Persistence & Prefix Fork (`SessionManager` + `JsonlSessionStore`)

All session mutations append immutable entries linearly to JSONL without deleting history (`SessionEntry` has 6 variants: `Message`, `Compaction`, `State`, `Checkpoint`, `UsageRecord`, and forward-compatible `Unknown`). `JsonlSessionStore` self-heals truncated trailing crash lines automatically and updates `SessionHeader` (`title`, `parentSessionId`, `parentEntryId`, `metadata`) atomically:

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));

try (SessionManager sessions = SessionManager.builder(agent, store)
                .cwd(Path.of(".").toAbsolutePath().toString())
                .modelRegistry(ModelRegistry.of(primaryModel, fastModel))
                .onEvent(ev -> {
                    // Started / StateChanged / Compacted / CompactFailed /
                    // Forked / Renamed / Reset / Evicted / Closed
                })
                .onError(err -> log.warn("session listener failed", err)) // explicit handlers replace agent.errorHandler()
                .build();
        AgentSession session = sessions.open("session-1")) {

    session.run("Option A: design the auth module.");
    String checkpoint = sessions.leafId("session-1");
    session.run("Elaborate on Option A.");

    // 1) Fork any prefix entry into a new independent session (replaces in-place tree navigation)
    try (AgentSession forked = sessions.fork(session, checkpoint, "session-1-fork")) {
        forked.run("Explore Option B in the forked session.");
    }

    // 2) Rename (atomic header update), auxiliary usage accounting, and history inspection
    sessions.rename(session, "Auth module design");
    sessions.appendUsage("session-1", "classifier", "openai", "gpt-5.4-mini", new Usage(120, 20, 0, 0, 0, 140));
    Usage total = sessions.totalUsage("session-1"); // aggregates turns, compactions & appendUsage
    List<SessionEntry> entries = sessions.entries("session-1");
}
```

Session listener failures are fault-isolated: by default they are routed to `Agent.errorHandler()`; calling `SessionManager.Builder.onError(...)` replaces that fallback and composes multiple explicit handlers in registration order.

Checkpoint-aware stores and host-driven eviction:

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));
SessionManager sessions = SessionManager.builder(agent, store)
        .maxActiveSessions(500)   // opportunistic oldest-idle eviction on open/fork
        .build();

sessions.evictIdleOlderThan(Duration.ofMinutes(30)); // host-scheduled; no background thread
```

* `SessionStore.appendIfLeaf(sessionId, expectedLeafId, entries)` and `supportsConditionalAppend()` provide an O(1) tail conditional append: `expectedLeafId` must match the current tail entry ID (`null` is valid only for an empty session). `JsonlSessionStore` enforces single-host mutual exclusion via JVM stripe locks + `FileChannel.lock()` and does not provide cross-host distributed fencing.
* `SessionEvent.Evicted` (not `Closed`) is emitted for idle eviction; `SessionManager.Builder.onError(...)` still covers listener failures.

### 7.3 Automatic & Manual Compaction (`Compactor`)

`Compactor` implements `AgentInterceptor` with CJK/non-ASCII-aware token estimation, explicit `TOOL_ERROR` preservation in summary prompts, `ThinkingLevel.OFF` by default on summarizer calls (overridable via `withSummarizerOptions`), and two automatic triggers:
1. **Threshold compaction**: compacts older turns when estimated tokens (including system prompt, tool declarations, and history) reach `contextWindow - reserveTokens`.
2. **Overflow recovery**: catches provider context-overflow errors, forces progress (including giant trailing `ToolResult` turns), and retries the turn seamlessly.

```java
// Automatic compaction attached as an AgentInterceptor
Compactor compactor = Compactor.of(fastModel, 16_384, 20_000)
        .withContextWindow(128_000); // optional override of model.info().contextWindow()

Agent agent = Agent.builder(primaryModel)
        .interceptor(compactor)
        .build();

// Manual compaction committed into SessionManager
compactor.summarize(session.messages(), "Preserve file paths and key decisions")
        .ifPresent(c -> sessions.compact(session, c));
```

---

## 8. Workspace, Skills, Code Mode, MCP, ACP & Eval (`ji-agent`, `ji-codemode`, `ji-mcp`, `ji-acp`, `ji-eval`)

### 8.1 `Workspace` Plugin

`Workspace` implements `AgentPlugin`, bundling path-confined workspace file tools (defaulting to `READ_ONLY`), resource discovery, and a shared `JsonlSessionStore`:

```java
Workspace ws = Workspace.of(Path.of("./repo")) // defaults to READ_ONLY; use .allTools() to opt into write/edit/bash
        .withConfine(true)                     // default true: blocks traversal and chained/dangling symlink escapes for file tools
        .withLoadResources(true)               // discovers AGENTS.md / CLAUDE.md and .agents/skills SKILL.md
        .withSessionsDirectory(Path.of("./sessions"));

Agent agent = Agent.builder(model)
        .plugin(ws)
        .build();

// Reuse the workspace's shared JsonlSessionStore
try (SessionManager sessions = ws.sessions(agent).build()) {
    // Derive isolated child workspaces (validates identifier safety)
    Workspace tenantWs = ws.resolve("tenant-a");
}
```

For untrusted or multi-tenant workloads, replace the default host runner (not an OS sandbox) with a real isolation backend:

```java
Workspace ws = Workspace.allTools(Path.of("./repo"))
        .withCommandRunner(new MyContainerRunner())     // implements CommandRunner
        .withSandboxPolicy(SandboxPolicy.host()
                .withNetwork(SandboxPolicy.NetworkAccess.DENY)
                .withWritableRoots(List.of(Path.of("./repo"))));
```

`CommandRunner.capabilities()` must truthfully declare filesystem/network/environment/resource support; `SandboxPolicy.validate(...)` fails closed before `bash` runs when a required dimension is not enforceable. `Workspace.resolve(...)` inherits both the runner and the policy. See `docs/security-model.md` for the threat model.

`StandardTools` summary:
* **`READ_ONLY`** (default): path-confined `read` (line-sliced text & base64 multimodal image reads), `ls`, `find` (glob matching with hierarchical `.gitignore`/`.ignore` support), `grep` (regex search with hierarchical `.gitignore`/`.ignore`, `glob` filter, `contextLines`, and output bounds).
* **`ALL`** (opt-in via `Workspace.allTools(path)` or `.allTools()`): adds path-confined `write` and `edit` (exact match with unique line-trimmed fallback, CRLF preservation, and unified diff output), plus `bash` delegated to the configured `CommandRunner` (default: `/bin/sh -c` with progress streaming, timeout, and cancellation kill; sensitive environment variables are stripped by default — `OPENAI_*`/`ANTHROPIC_*`/`GEMINI_*`/`GOOGLE_API_*`/`AWS_*`/`AZURE_*`/`GCP_*` prefixes and names containing `API_KEY`/`TOKEN`/`SECRET`/`PASSWORD`/`PASSWD`/`PRIVATE_KEY`/`CREDENTIAL`, configure exemptions/full inheritance only via `SandboxPolicy.withEnvironment(inherit, allowlist)` on a `Workspace` policy — **the default host runner is not OS-sandboxed**; pair with `Approval` or an isolated `CommandRunner` + `SandboxPolicy` when running untrusted commands).

### 8.2 MCP Bridge (`ji-mcp` / `McpPlugin`)

Add the standalone `io.github.bubbletea007:ji-mcp` module (which brings in `io.modelcontextprotocol.sdk:mcp` directly). Supports Stdio and Streamable HTTP transports across both session-based and stateless `2026-07-28` protocols (`Protocol.AUTO` narrow negotiation fallback, or `.stateless()` direct `server/discover`), bounded `listTools` pagination with cycle detection, `ToolAnnotations` propagation, automatic demotion to `Exposure.DEFERRED` for tools with provider-hostile parameter names (e.g. `$vectorSearch`), duplicate tool-name fail-fast, and cumulative output truncation (default 20,000 chars):

```java
try (McpPlugin mcp = McpPlugin.builder()
        .server(McpConnection.ServerConfig.Stdio.of("fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."))
        .server(McpConnection.ServerConfig.Http.withBearerToken("remote", "https://mcp.example.com/mcp", () -> token)
                .stateless()) // optional: direct stateless MCP 2026-07-28 (default AUTO negotiates)
        .prefixToolNames(true)
        .maxOutputChars(20_000)
        .connect()) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .build();
    System.out.println(agent.run("Inspect the available MCP tools and run a check").text());
}
```

MCP-reported `ToolAnnotations` are untrusted hints: by default every discovered MCP tool receives `AgentTool.Annotations.UNTRUSTED` (`readOnly=false`, `destructive=true`, `idempotent=false`, `openWorld=true`), so remote declarations never bypass approval, result caching, guard exemptions, or sequential scheduling. Only for fully trusted servers, opt in via `McpPlugin.withTrustAnnotations(true)` (Spring: `ji.mcp.trust-annotations: true`) to pass the reported annotations through, or use `McpPlugin.withAnnotationsMapper(...)` for per-tool control.

### 8.3 Agent Client Protocol (ACP v1) Server (`ji-acp`)

Add the optional `io.github.bubbletea007:ji-acp` module (zero extra runtime dependencies beyond `ji-agent-core`) to expose any `Agent`, `SessionManager`, or custom `AcpSessionFactory` over NDJSON JSON-RPC 2.0 stdio to ACP-compatible IDEs (JetBrains IntelliJ IDEA, Zed, etc.):

```java
AcpServer.builder(sessionManager)
        .name("ji-agent")
        .modelRegistry(registry)
        .approval(handler -> Approval.builder(handler).forDestructive().build())
        .serveStdio();
```

Supported ACP v1 methods and mappings:
* `initialize`: negotiates `protocolVersion: 1`, advertises `promptCapabilities` (`image`, `embeddedContext`), `loadSession`, and `sessionCapabilities` (`close`, plus `list` and `delete` when backed by `SessionManager`).
* `session/new`, `session/load` (with history replay via `session/update`), `session/list`, `session/close`, `session/delete`.
* `session/prompt` & `session/cancel`: decodes `text`/`image`/`resource`/`resource_link` prompt blocks, streams `agent_thought_chunk`, `agent_message_chunk`, `tool_call`, `tool_call_update` (with native `diff` blocks for `edit`/`write` tools), `plan` (via `AcpClient.updatePlan(...)`), and `usage_update`, and aborts cleanly on `session/cancel`.
* Native slash commands (`available_commands_update`): built-in `/clear` (resets session history) plus custom commands via `AcpServer.Builder.command(name, desc, inputHint, handler)`.
* `session/set_config_option`: dynamically switches `model` (via `ModelRegistry`) and `thought_level` (via `ThinkingLevel`), emitting `config_option_update` on state changes.
* `session/request_permission`: exposed via `AcpClient.approvalHandler()` (or `AcpServer.Builder.approval(...)`) with per-session caching for `allow_always` / `reject_always`.
* `fs/read_text_file` & `fs/write_text_file`: available on `AcpClient` when the client advertises `fs.readTextFile` / `fs.writeTextFile`.

See [`AcpStdioExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) for a complete runnable stdio server and IDE `acp.json` snippet.

### 8.4 Testing, VCR Replay & Evaluation Suites (`ji-eval`)

Add the optional `io.github.bubbletea007:ji-eval` module (zero extra runtime dependencies beyond `ji-agent-core`, JUnit-agnostic) for deterministic tests and CI deployment gates:

* **`MockChatModel`**: thread-safe scripted `ChatModel` (`enqueueText`, `enqueueThinking`, `enqueueToolCall`, `enqueueStructured`, `enqueueError`, `onRequest`) with request recording (`requests()`, `callCount()`, `lastRequest()`).
* **`RecordingChatModel`**: VCR-style JSONL cassette wrapper (`record`, `replay`, `auto`) freezing LLM replies with `Vcr.MatchMode.BY_REQUEST` (SHA-256 request fingerprint, concurrency-safe) and `Vcr.MatchMode.SEQUENTIAL`.
* **`RecordingTools`**: symmetric VCR-style `AgentInterceptor` (`record`, `replay`, `auto`, `.onlyTools(...)`, `.excludeTools(...)`) freezing external tool I/O so new prompts, models, or compaction policies can be evaluated offline against identical real-world snapshots.
* **`Grader`**: composable `@FunctionalInterface` with built-in output graders (`contains`, `matches`, `exactMatch`), tool trajectory graders (`calledTool`, `notCalledTool`, `calledToolsInOrder`, `toolArgumentsMatch`, `noToolErrors`), budget graders (`withinTurns`, `withinTokens`, `withinDuration`), and structured LLM-as-a-Judge (`llmJudge(judgeModel, rubric, passThreshold)`).
* **`Eval`**: concurrent virtual-thread dataset runner (`.target(AgentRunner)` or custom `.task(Function<Eval.Case, AgentResponse>)`) supporting single-turn, multi-turn (`history`), and multimodal (`Message.User input`) cases, producing `Eval.Report` with ASCII `summary()` (including `cacheHit%`) and `assertPassRate(double)` / `assertAllPassed()`.
* **`SessionReplay`**: loads production JSONL transcripts (`fromJsonl`, `fromPath`, `fromEntries`) with compaction-aware projection, slices right before any user turn (`sliceLastTurn`, `sliceAtTurn`, `sliceAtEntry`), and provides thread-safe zero-side-effect tool replay interceptors (`toolInterceptor()` strict fail-closed and `toolInterceptorWithFallback()`).

```java
// Turn a production bad-case JSONL transcript into a deterministic CI regression test
SessionReplay replay = SessionReplay.fromPath(Path.of("fixtures/bad-case-42.jsonl"));
SessionReplay.Slice slice = replay.sliceLastTurn();

Agent candidate = productionAgent.toBuilder()
        .systemPrompt(improvedPrompt)
        .interceptor(slice.toolInterceptor()) // replays recorded tool outputs; zero live side effects
        .build();

Eval.Report report = Eval.suite("support-eval")
        .target(candidate)
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "Accurate and polite"))
        .addCase(slice.toCase("prod-bug-42", Grader.calledTool("lookup_order"), Grader.notContains("hallucinated")))
        .addCase("faq", "Return policy?", Grader.contains("7 days"))
        .concurrency(4)
        .run()
        .assertPassRate(0.95);
```

### 8.5 Agent Skills Progressive Disclosure (`Skills` & `SkillSources`)

`Skills` (`ji.middleware`) implements the 3-tier `agentskills.io` (`SKILL.md`) progressive disclosure model strictly on `ji.core` public APIs (KV-cache-stable: Tier 2 instructions load via tool results instead of mutating the system prompt):
* **Tier 1 (Catalog)**: compact `<available_skills>` XML metadata in the static system prompt, or zero-dependency BM25 `search_skills` when `searchThreshold` is exceeded.
* **Tier 2 (Activation)**: read-only `activate_skill` loads full Markdown instructions on demand; optional `/skill:<name>` slash command expansion for user-triggered activation.
* **Tier 3 (Resources)**: conditional read-only `read_skill_resource` exposes bundled `references/`, `assets/`, or `scripts/` strictly confined to each skill's root directory (rejecting traversal, symlink escapes, and binary files).

```java
Skills skills = Skills.builder()
        .source(SkillSources.workspace(Path.of(".")))          // scans .agents/skills (confined)
        .source(SkillSources.classpath("bundled-skills"))      // exploded dirs & JARs
        .enableSlashCommands()                                 // supports /skill:<name> args
        .searchThreshold(25)                                   // switch to BM25 search_skills above 25 skills
        .build();

Agent agent = Agent.builder(model)
        .plugin(skills)
        .build();
```

`Workspace.of(root)` automatically discovers `.agents/skills` when `loadResources` and `loadSkills` are enabled; opt into user-global `~/.agents/skills` explicitly via `SkillSources.userHome()`.

### 8.6 Sandboxed Programmatic Tool Calling (`ji-codemode`)

Add the optional `io.github.bubbletea007:ji-codemode` module (backed by GraalJS Community 25.6+ MIT/UPL-1.0, isolated behind package-private `GraalJsRuntime`) to let the model orchestrate multi-step tool calls, loops, filtering, and concurrent `Promise.all` inside a locked-down ES2024 sandbox without flooding the LLM context window:

```java
try (CodeSandbox sandbox = CodeSandbox.builder()
        .timeout(Duration.ofSeconds(30))
        .maxStatements(1_000_000)
        .maxToolCalls(64)
        .maxConcurrentToolCalls(8)
        .build()) {

    CodeMode codeMode = CodeMode.builder()
            .tools(StandardTools.readOnly(Path.of("."), true))
            .sandbox(sandbox) // shared Engine; caller owns sandbox.close()
            .build();

    Agent agent = Agent.builder(model)
            .plugin(Workspace.of(Path.of(".")).withTools(Workspace.ToolsMode.NONE)) // AGENTS.md without duplicate direct tools
            .plugin(codeMode)
            .build();
}
```

Wrapped tools are registered as `Exposure.DEFERRED` and invoked through `AgentTool.Context.callTool(name, args, cancel)`, preserving every `AgentInterceptor`, `Approval`, `CancellationToken` (including sandbox timeout cancellation of blocking nested tools), and usage guardrail. See [`FullStackCodingAgentExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java) and [`CodeModeEvalBenchmarkExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/CodeModeEvalBenchmarkExample.java).

---

## 9. Spring Boot 4 Auto-Configuration (`ji-spring-boot-starter`)

Adding `ji-spring-boot-starter` activates four ordered auto-configurations — `JiModelsAutoConfiguration`, `JiWorkspaceAutoConfiguration`, `JiMcpAutoConfiguration`, and `JiAutoConfiguration` — and ships `META-INF/spring-configuration-metadata.json` for IDE property completion. Missing optional dependencies are rendered by `JiFailureAnalyzer` as a Spring Boot `APPLICATION FAILED TO START` diagnosis.

### 9.1 Full `application.yml` Reference

```yaml
ji:
  models:
    reasoner:
      type: openai                         # openai (default) | anthropic | gemini
      provider: deepseek                   # logical provider name for ModelRegistry keys
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro               # required
      api-mode: chat-completions           # optional: responses (default on official OpenAI) | chat-completions (default on compatible hosts)
      headers:                             # optional static HTTP headers sent with every request
        x-tenant: acme
      extra-body:
        thinking:
          type: enabled
      reasoning: true
      default-max-tokens: 8192
      context-window: 1000000
      ttfb-timeout: 60s                  # optional; response-headers timeout (default 60s)
      idle-timeout: 120s                 # optional; SSE inter-chunk idle gap (default 2m)
      # total-timeout: 10m               # optional; end-to-end budget (unset = no total cap)
      max-sse-frame-bytes: 4MB             # optional; DataSize SSE frame/line cap (default 4 MiB, min 1 KiB)
      http-proxy: ""                       # optional HTTP proxy, e.g. http://127.0.0.1:7890
      max-retries: 2                       # max retry attempts (0 disables retries)
      primary: true                        # marks this ChatModel bean @Primary
    claude:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
      model: claude-sonnet-5-5
      extra-body:                          # optional model-level top-level JSON fields for any provider
        cache_control:
          type: ephemeral
          ttl: 1h
  agent:
    model: reasoner                        # bean name or provider/modelId (required if multiple models & no primary)
    system-prompt: "You are Ji."
    # thinking-level: medium               # optional: off | minimal | low | medium | high | xhigh | max (unset = model default)
    tool-execution-mode: parallel          # parallel (default) | sequential
    executor-mode: auto                    # auto | spring | virtual; auto uses Boot's applicationTaskExecutor only when spring.threads.virtual.enabled=true, otherwise core virtual threads
    max-turns: 50                          # default 50 (0 = unlimited)
    max-handoffs: 10                       # default 10 (0 = unlimited)
    run-timeout: 120s
    max-total-tokens: 0                    # default 0 (0 = unlimited)
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # default true: scans non-@Lazy singleton beans for @Tool methods
  skills:
    enabled: true                          # default true; auto-configures Skills plugin when sources/locations/beans exist
    locations:                             # supports classpath*:, classpath:, file:, and nested Fat-JAR resources
      - classpath*:skills/
    disclosure: tools                      # tools (default) | prompt-only
    collision-policy: first-wins           # first-wins (default) | last-wins | fail-fast
    slash-commands: false                  # default false; expands /skill:<name> prompts
    strict: false                          # default false; fails startup on any skill diagnostic
    max-resource-bytes: 256KB              # optional; Tier 3 read_skill_resource cap (default 256KB, min 1KB)
    search-threshold: 0                    # default 0 (inline catalog); >0 switches to BM25 search_skills
  workspace:
    path: ./workspace                      # requires ji-agent on classpath (otherwise startup fails fast)
    tools: read-only                       # none (default) | read-only | all
    confine: true                          # default true
    load-resources: true                   # default true
    bash-env-allowlist: []                 # optional; env var names exempt from bash scrubbing
    inherit-full-bash-env: false           # optional; true restores full parent env for bash (not recommended)
  session:
    dir: ./sessions                        # requires ji-agent; omit when using a custom SessionStore
    fsync: false                           # optional; fsync after each JSONL append (default false)
    cwd: ./workspace                       # recorded in SessionHeader.cwd; defaults to ji.workspace.path
    compaction:
      enabled: true                        # auto-configures Compactor interceptor bean
      model: reasoner                      # optional summarizer model (defaults to primary model)
      reserve-tokens: 16384
      keep-recent-tokens: 20000
      # context-window: 128000             # optional; summarizer context-window override
  mcp:
    prefix-tool-names: true                # optional; defaults to true when multiple servers are configured
    max-output-chars: 20000
    trust-annotations: false               # optional; only enable for fully trusted MCP servers
    servers:
      docs:
        transport: http                    # optional; auto-inferred from url/command
        url: https://mcp.example.com/mcp   # auto-infers HTTP transport
        headers: {}                        # optional static HTTP headers
        timeout: 30s                       # optional; request timeout (default 30s)
        protocol: stateless                # auto (default) | session | stateless
      git:
        command: mcp-git                   # auto-infers STDIO transport
        args: ["--stdio"]
        env: {}                            # optional; environment variables for the stdio server
```

### 9.2 Auto-Wiring & Extension Points

1. **Named `ChatModel` beans, `ModelsBuilderCustomizer` & `ModelRegistry`**: each `ji.models.<name>` entry registers a `ChatModel` bean named `<name>` (failing fast on bean-name collisions or multiple `primary: true` entries; backs off if you define your own `@Bean ChatModel`), applies `ModelsBuilderCustomizer` beans (e.g., to inject a custom `HttpClient` or `RetryPolicy`), aggregates all `ChatModel` beans into `ModelRegistry`, and injects ordered `HttpInterceptor` beans into all managed models.
2. **Prototype `Agent.Builder`, singleton `Agent` & Micrometer `Observation`**: exposes a `@Scope("prototype") Agent.Builder` (for request/tenant-scoped derivations) alongside the singleton `Agent`, automatically collecting all `AgentTool<?>`, `AgentInterceptor` (including `Compactor` when `ji.session.compaction.enabled=true` and an automatic Micrometer `Observation` interceptor `ji.agent.run`/`ji.agent.model`/`ji.agent.tool` whenever `ObservationRegistry` is on the classpath), `AgentPlugin` (including `Workspace` and declarative `McpPlugin` when `ji.mcp.servers.*` is configured), and `AgentEvent.Listener` beans, plus scanning non-`@Lazy` singleton beans for `@Tool` methods (CGLIB and JDK dynamic proxy safe, skipping `ScopedProxyFactoryBean`, failing fast on duplicate tool names).
   * **Avoiding circular dependencies**: if a `@Tool`-annotated Spring bean injects `Agent`, mark the injection `@Lazy Agent`, or set `ji.agent.scan-tool-beans=false` and register explicit `@Bean AgentTool<?>` beans.
3. **`SessionManager` auto-wiring**: activates when a single `Agent` and a `SessionStore` exist (auto-closed on context shutdown), wiring all `SessionEvent.Listener` beans and `SessionManagerBuilderCustomizer` beans.
4. **Conditional activation & fail-fast diagnostics**: `ji-agent` and `ji-mcp` are optional starter dependencies. `Workspace` activates on non-blank `ji.workspace.path` (and `JsonlSessionStore` on non-blank `ji.session.dir`); configuring either without `ji-agent` **fails fast** with a `JiConfigurationException` rendered by `JiFailureAnalyzer`. For MCP: when no `ji.mcp.servers.*` are configured the plugin backs off; when servers **are** configured without `ji-mcp` (or `io.modelcontextprotocol.sdk:mcp`), startup **fails fast** with an actionable message.
5. **JVM target**: `ji-spring-boot-starter` currently targets standard JVM runtimes (Java 21+ with Virtual Threads) and does not yet ship GraalVM Native Image / Spring AOT runtime hints.

---

## 10. Error Codes (`JiException`) & Enforced Architecture Boundaries

### 10.1 `JiException.Code` Reference

| Code | Meaning | Retryable (`retryable()`) |
|---|---|---|
| `AUTH` | Missing API key or HTTP 401/403 authentication failure | No (eligible for `withFallback`) |
| `PROVIDER` | Provider HTTP 4xx/5xx, transport failure, or protocol error | `true` for 429/5xx/transient I/O, carries `retryAfter()` |
| `TIMEOUT` | HTTP or per-run timeout | Transport timeout is retryable/fallback-eligible before first delta |
| `ABORTED` | Cancelled via `CancellationToken` or `session.abort()` | No |
| `BUDGET_EXCEEDED` | Exceeded `maxTurns`, `maxTotalTokens`, or `maxHandoffs` budget | No |
| `GUARDRAIL` | Cancelled by a parallel input guardrail tripwire (`Interceptors.parallelGuard`) | No |
| `INVALID_JSON` | JSON serialization/deserialization or structured output parse failure | No |
| `INVALID_CONFIG` | Invalid model or builder configuration | No |
| `TOOL` | Tool argument validation, path escape, or execution failure | No |
| `SESSION` | Session persistence, compaction, or tree operation failure | No |
| `INTERNAL` | Unexpected internal failure | No |

### 10.2 ArchUnit Guardrails

Run `./mvnw clean verify` to execute all tests and 14 ArchUnit rules ([ArchitectureTest.java](../arch-tests/src/test/java/io/github/bubbletea007/ji/arch/ArchitectureTest.java)):
* `ji-agent-core` enforces a strict 4-package DAG (`ji.ai -> ji.core -> {ji.session, ji.middleware}`) with zero backdoors (`ji.middleware` uses only public `ji.ai`/`ji.core` APIs) and forbids filesystem/process I/O (`java.nio.file`, `java.io.File`, `FileInputStream/OutputStream/Reader/Writer`, `RandomAccessFile`, `ProcessBuilder`, `Runtime`, `Process`, `ProcessHandle`), Spring, MCP SDK, `ji.acp`, `ji.eval`, OkHttp, Kotlin, SLF4J, and Jackson 2; optional modules (`ji-agent`, `ji-mcp`, `ji-acp`, `ji-eval`) are strictly mutually independent.
* Public API signatures across all modules (including arrays, superclasses, interfaces, recursive generic type arguments, `throws`, and annotations) never expose `tools.jackson.*`, `com.fasterxml.jackson.*`, or `io.modelcontextprotocol.*`.
* Public concrete classes in core/extension modules are `final`, zero `internal` packages exist, zero package cycles exist, and zero direct `System.out` / `System.err` calls appear in SDK production code.

---

## 11. Production Observability & Multi-Tenant Security

`ji-agent-core` deliberately keeps zero telemetry or logging framework dependencies. Production services wire tracing, metrics, and tenant isolation at the application edge via `AgentInterceptor` and immutable `Agent` / `Workspace` composition.

### 11.1 Observability (OpenTelemetry / Micrometer Bridge)

Wrap `interceptRun`, `interceptModel`, and `interceptTool` in a single `@Bean AgentInterceptor` (or register it on `Agent.builder().interceptor(...)`) to emit GenAI spans, latency timers, and token counters directly from `AgentResponse.Metrics`:

```java
AgentInterceptor telemetry = new AgentInterceptor() {
    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        // Start an OpenTelemetry span or Micrometer Observation around the full run
        AgentResponse res = next.proceed(call);
        AgentResponse.Metrics m = res.metrics();
        // Export zero-overhead kernel metrics to Micrometer / OpenTelemetry:
        //   ttft:           m.firstTokenMs()
        //   modelDuration:  m.modelDurationMs()
        //   toolDuration:   m.toolDurationMs()
        //   toolCalls/Err:  m.toolCalls(), m.toolErrors()
        //   tokens/cache:   res.usage().input(), res.usage().output(), res.cacheHitRate()
        //   stopReason:     res.stopReason()
        return res;
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        // Span attributes: call.sessionId(), call.turn(), call.model().info().id()
        return next.proceed(call);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        // Span attributes: call.toolCall().name(), call.toolCall().id(), call.parentToolCallId()
        return next.proceed(call);
    }
};
```

For raw HTTP transport metrics (status codes, retry counts, provider `request-id` headers), attach an `HttpInterceptor` to your `ChatModel` builders (or declare a Spring `@Bean HttpInterceptor`).

### 11.2 Multi-Tenant & Security Checklist

1. **Share immutable `Agent`, isolate per-request state**: `Agent` is immutable and thread-safe—register it as a singleton and pass trusted caller identity (`tenantId`/`userId`) via `agent.stream(...).context(TENANT_ID, tenantId)` (propagated across parallel tools and subagents without `ThreadLocal`), along with any per-call tools, interceptors, `ChatOptions`, or `CancellationToken`.
2. **Isolate tenant workspaces**: derive per-tenant roots with `Workspace tenantWs = baseWorkspace.resolve(tenantId)` (which validates `tenantId` against path traversal and isolates both workspace files and `.ji/sessions`). Keep `confine = true` (default) so symlinks and `..` cannot escape the tenant root.
3. **Least-privilege tools & `bash` sandboxing**: keep `Workspace.of(root)` (`ToolsMode.READ_ONLY`) as the default. When opting into `ToolsMode.ALL`, note that `bash` runs in the host process (with sensitive env vars stripped by default — see §8.1) but is **not** an OS sandbox—always gate destructive tools with `Approval` / `AgentInterceptor.guardTool(...)` and run `bash` inside a container, microVM, or dedicated unprivileged worker.
4. **Never share mutable caches across tenants**: `Interceptors.cacheReadOnlyTools(...)` memoizes read-only tool outputs in memory. Scope cache instances per tenant or per `AgentSession`, never as a global singleton across unrelated tenants.
5. **Enforce hard budgets**: configure `maxTurns`, `runTimeout`, `maxTotalTokens`, and `maxHandoffs` on `Agent.builder()` (or `ji.agent.*` in `application.yml`) so runaway loops or adversarial prompts terminate predictably with `JiException.Code.BUDGET_EXCEEDED` or `TIMEOUT`.
6. **Protect secrets and headers**: never log raw API keys or tenant auth tokens in `HttpInterceptor` or `AgentEvent.Listener`; pass per-request tenant correlation headers cleanly via `HttpInterceptor` or per-model static `headers`.

### 11.3 Known Limitations (0.5.0)

* **`JsonlSessionStore` durability & concurrency**: Combines per-JVM stripe locks with cross-process `FileChannel.lock()` mutual exclusion across all read/write paths and self-heals a truncated trailing line after an abrupt JVM crash. Per-append `fsync` is opt-in (`new JsonlSessionStore(dir, true)` / `ji.session.fsync: true`) and disabled by default for throughput. `appendIfLeaf(...)` provides local O(1) tail conditional append, not cross-host distributed fencing.
* **MCP scope**: `McpPlugin` exposes MCP **tools** (`listTools`/`callTool`, annotations, pagination, stateless `2026-07-28` fallback). MCP resources, prompts, roots, sampling, and elicitation are not currently integrated.
* **ACP scope**: `AcpServer` implements ACP v1 core session/prompt/permission/config/plan/diff/fs flows, but `session/list` returns the full filtered list without cursor pagination and does not invoke client-side terminal APIs.
* **`@Tool` discovery**: Only `public` methods are scanned (including public interface/superclass methods behind JDK/CGLIB proxies), and classes with parameterized `@Tool` methods must be compiled with `-parameters`. For reflection-free registration, use `AgentTool.of(name, desc, Schema, decoder, handler)` or `AgentTool.ofMap(...)`.
* **`Schema` local validation**: Enforces the strict-first LLM subset (`type`, `properties`, `required`, `additionalProperties`, `items`, `enum`, `anyOf`, `pattern`, `minimum`/`maximum`). Draft 2020-12 keywords such as `oneOf`, `allOf`, `$ref`, `minLength`, and `format` are preserved in `Schema#toMap()` when passed via `Schema.fromMap(...)` (causing `strictCompatible()` to return `false`), but are not locally validated.
* **`AgentSession` lifecycle**: `Agent` is immutable and thread-safe for singleton sharing; an `AgentSession` is designed for single-owner conversational use, and `AgentSession#close()` performs a graceful blocking abort-and-wait (`awaitDone()`) until an in-flight run exits (tools should honor `ctx.cancellation()`).
* **Durable resume scope**: only top-level tool calls participate in the checkpoint state machine; a nested `ctx.callTool(...)` that returns `ToolResult.suspended(...)` fails closed as `ToolResult.error`. `AgentResponse` gained `logicalRunId` / `usageBreakdown` / `suspended`; see the 0.4.0 migration notes in `CHANGELOG.md`.
* **Session eviction**: `evictIdleOlderThan(...)` and `maxActiveSessions(...)` are pull-based; ji-agent starts no background scheduler, and a cap may be transiently exceeded while every active session is running.
* **Spring Boot starter**: Auto-configures Micrometer `Observation` instrumentation (`ji.agent.run`/`model`/`tool`) automatically when `ObservationRegistry` is present, but does not yet ship GraalVM native/AOT runtime hints.
