# ji-agent Integration Guide

**English** | [简体中文](integration-guide.zh-CN.md) | [Back to README](../README.md)

> The agent execution loop, append-only session tree, non-destructive compaction, and composable interceptor architecture of `ji-agent` are inspired by [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi). Every API, configuration property, and behavior documented below corresponds strictly to the current implementation in this repository.

---

## Table of Contents

1. [Requirements & Module Selection](#1-requirements--module-selection)
2. [Maven Dependencies](#2-maven-dependencies)
3. [Models & Resilient Routing (`ji.ai`)](#3-models--resilient-routing-jiai)
4. [Building Agents, Tools & Structured Outputs (`ji.core`)](#4-building-agents-tools--structured-outputs-jicore)
5. [Streaming Events, Cancellation & Guardrails](#5-streaming-events-cancellation--guardrails)
6. [Lifecycle Interceptors & Human-in-the-Loop Approvals (`AgentInterceptor` & `Approval`)](#6-lifecycle-interceptors--human-in-the-loop-approvals-agentinterceptor--approval)
7. [Multi-Turn Sessions, Append-Only Tree & Compaction (`AgentSession` & `ji.session`)](#7-multi-turn-sessions-append-only-tree--compaction-agentsession--jisession)
8. [Sandboxed Workspace Tools, MCP, ACP & Eval (`ji-agent`, `ji-acp`, `ji-eval`)](#8-sandboxed-workspace-tools-mcp-acp--eval-ji-agent-ji-acp-ji-eval)
9. [Spring Boot 4 Auto-Configuration (`ji-spring-boot-starter`)](#9-spring-boot-4-auto-configuration-ji-spring-boot-starter)
10. [Error Codes (`JiException`) & Enforced Architecture Boundaries](#10-error-codes-jiexception--enforced-architecture-boundaries)

---

## 1. Requirements & Module Selection

* **JDK**: Java 21+
* **Spring Boot** (only when using the starter): Spring Boot 4.x (aligned to `4.2.0`)

| Use Case | Module(s) to Add |
|---|---|
| Pure in-memory / server-side agent with zero file or process I/O | `ji-agent-core` |
| Sandboxed workspace tools (`read`/`write`/`edit`/`ls`/`find`/`grep`/`bash`), `AGENTS.md`/`SKILL.md` discovery, JSONL persistence | `ji-agent` (transitively brings in `ji-agent-core`) |
| Connecting to MCP servers | `ji-agent` + `io.modelcontextprotocol.sdk:mcp` (marked `<optional>true</optional>` in `ji-agent`) |
| Exposing an agent to JetBrains IDEs / Zed over ACP v1 | `ji-acp` (depends only on `ji-agent-core`; zero extra runtime dependencies) |
| Testing, VCR JSONL replay & CI agent evaluation | `ji-eval` (depends only on `ji-agent-core`; zero JUnit or third-party dependencies) |
| Spring Boot 4 auto-configuration | `ji-spring-boot-starter` (optionally add `ji-agent` for `Workspace`, `JsonlSessionStore`, and declarative `McpPlugin`) |

Strict cycle-free package layering (enforced by ArchUnit):
* `ji.ai`: stateless `ChatModel` HTTP/2 SSE providers, protocols, `Schema`, `AssistantEvent`, `CancellationToken`, `JiException`.
* `ji.core`: immutable `Agent`, `AgentSession`, `Handoff`, `ToolSearch`, `AgentTool`, `AgentInterceptor`, `Interceptors`, `Approval`, `SignalBus`.
* `ji.session`: append-only `SessionManager`, `SessionStore`, `SessionInterceptor`, `Compactor`.
* `ji.agent` / `ji.mcp`: `Workspace`, `StandardTools`, `WorkspaceResources`, `JsonlSessionStore`, `McpPlugin`.
* `ji.acp`: zero-extra-dependency ACP v1 NDJSON JSON-RPC 2.0 server (`AcpServer`, `AcpClient`, `AcpSessionFactory`).
* `ji.eval`: zero-extra-dependency testing & evaluation (`MockChatModel`, `RecordingChatModel`, `RecordingTools`, `Grader`, `Eval`).
* `ji.spring`: Spring Boot 4 auto-configuration and `@ConfigurationProperties`.

---

## 2. Maven Dependencies

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.3.0</version>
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

  <!-- Optional: Workspace tools, JsonlSessionStore, and MCP bridge -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- Optional: add explicitly only when using McpPlugin against real MCP servers -->
  <dependency>
    <groupId>io.modelcontextprotocol.sdk</groupId>
    <artifactId>mcp</artifactId>
    <version>2.2.0</version>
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
ChatModel astra = Models.openai("gpt-6.2-astra")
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
ChatModel deepseek = Models.compatible("https://api.deepseek.com/v1", "deepseek-v4-pro")
        .provider("deepseek")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .timeout(Duration.ofSeconds(60))
        .build();
```

`Models.Builder` also supports `.apiKeySupplier(Supplier<String>)`, `.httpProxy("http://host:port")`, `.defaultMaxTokens(...)`, `.contextWindow(...)`, `.extraBody(key, value)` (model-level top-level JSON fields merged beneath per-request `ChatOptions.Builder.extraBody(...)`), and `.interceptor(HttpInterceptor)`.

### 3.2 Transport Interception via `HttpInterceptor`

`HttpInterceptor` wraps the entire HTTP + SSE call stack. Auth header validation runs *after* interceptors execute, allowing dynamic token headers or custom request-body fields:

```java
ChatModel model = Models.compatible("https://gateway.example.com/v1", "my-model")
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
// Up to 3 total attempts (initial + 2 retries), honoring Retry-After (seconds or HTTP-date)
ChatModel resilient = primary
        .withRetry(3)
        .withFallback(backup);

// Dynamic per-request routing
ChatModel router = ChatModel.routed(primary.info(), req ->
        req.context().messages().size() > 10 ? strongModel : fastModel);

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
* **Exposure (`AgentTool.Exposure`)**:
  * `DIRECT` (default): declared to the model and callable via nested `ctx.callTool(name, args)`.
  * `MODEL_ONLY`: declared to the model, blocked from nested `ctx.callTool(...)`.
  * `DEFERRED`: omitted from default model declarations, callable via `ctx.callTool(...)` or enabled via `session.setActiveTools(...)`.
  * `HIDDEN`: neither declared nor callable.
* **Nested calls**: `ctx.callTool("other_tool", Map.of(...))` routes through argument validation, interceptors, and events (max nesting depth 16), tagging events with `parentToolCallId`.

### 4.3 Multi-Agent Composition: Subagents (`agent.asTool`) & Peer Handoffs (`Handoff`)

1. **Subagent delegation (`agent.asTool(...)`)**: exposes any `Agent` as an isolated `AgentTool` on another `Agent`, propagating `CancellationToken`, `parentToolCallId`, and rolling up `Usage`:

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
        .build();

try (Handoff.Session session = Handoff.from(triage).maxHandoffs(5).newSession()) {
    session.run("My invoice #42 was charged twice"); // triage hands off -> billing responds
    // session.currentAgent() is now billing; subsequent turns route directly to billing
    session.run("Here is my receipt.");
}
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

### 4.5 Multimodal Input

```java
Message userMsg = Message.user(List.of(
        Content.text("Describe this image"),
        Content.image(base64Data, "image/png")));
AgentResponse resp = agent.run(List.of(userMsg));
```

---

## 5. Streaming Events, Cancellation & Guardrails

### 5.1 Fluent Streaming & Async Execution

```java
CancellationToken cancel = new CancellationToken();

AgentResponse response = agent.stream("Analyze the architecture")
        .onText(System.out::print)
        .onThinking(chunk -> System.out.print("[thinking] " + chunk))
        .onToolCall(tc -> System.out.println("\n[call] " + tc.name()))
        .onToolResult((tc, result) -> System.out.println("[done] " + tc.name() + " err=" + result.isError()))
        .withCancellation(cancel)
        .withOptions(ChatOptions.builder().temperature(0.2).build())
        .withTools(extraOneShotTool)
        .withInterceptor(extraOneShotInterceptor)
        .complete();

// Runs on a virtual thread; future.cancel(true) cancels the linked CancellationToken
CompletableFuture<AgentResponse> future = agent.stream("Background task").completeAsync();
```

### 5.2 Guardrails, Eager Dispatch, ToolSearch & Kernel Metrics

```java
Agent agent = Agent.builder(model)
        .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL) // default; readOnly()+idempotent tools dispatch eagerly during streaming
        .plugin(ToolSearch.of(manyMcpTools))                 // mounts catalog as DEFERRED + fixed search_tools/invoke_tool (KV-cache stable)
        .maxTurns(20)                                        // 0 = unlimited
        .runTimeout(Duration.ofSeconds(60))                  // per-run wall-clock timeout
        .maxTotalTokens(100_000)                             // throws BUDGET_EXCEEDED when exceeded
        .onEvent(event -> {
            // Fault-isolated global listener covering AgentStart, TurnStart, MessageStart,
            // MessageUpdate, MessageEnd, ToolExecutionStart, ToolExecutionProgress,
            // ToolExecutionEnd, TurnEnd, AgentEnd, and AgentFailed
        })
        .build();

AgentResponse res = agent.run("Analyze the incident");
AgentResponse.Metrics m = res.metrics(); // firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors, eagerToolHits
double cacheHitRate = res.cacheHitRate();

// Derive an immutable variant from a shared singleton Agent via toBuilder()
Agent fastVariant = agent.toBuilder().model(fastModel).removeTool("bash").maxTurns(5).build();
```

> **Runtime performance & accuracy guarantees**:
> * `JsonCodec` enforces deterministic sorted map keys across all outbound provider payloads, `loopGuard` keys, and VCR fingerprints; OpenAI Responses places system instructions as the leading `developer` message for prefix cache hits; `AnthropicProtocol` enables top-level automatic `cache_control` by default (overridable via `extraBody`, e.g. `ttl: "1h"`).
> * Under `ToolExecutionMode.PARALLEL`, tools annotated `.readOnly()` (`readOnly = true, idempotent = true`) dispatch eagerly on virtual threads as soon as their streaming `ToolCallEnd` seals across all 4 wire protocols (OpenAI Chat Completions, OpenAI Responses, Anthropic, Gemini), enforcing a read-after-write barrier; mixed batches with `.sequential()` tools use segmented barrier scheduling instead of degrading the entire batch to sequential.
> * `ToolSearch` ranks deferred tools with zero-dependency camelCase/snake_case + CJK bigram tokenization and BM25 IDF scoring (plus an optional pluggable `ToolSearch.Retriever`).
> * `Schema.validateToolArguments` applies lossless scalar coercion (`"42"` → `42L`, `"3.5"` → `3.5`, `"true"` → `true`) before validation, and unknown tool calls suggest closest visible names via edit distance (`Did you mean: "..."?`).
> * By default `thinkingLevel` is `null` (preserving each model's native default). Set `.thinkingLevel(ThinkingLevel.LOW / MEDIUM / HIGH / MAX / OFF)` explicitly to override.

---

## 6. Lifecycle Interceptors & Human-in-the-Loop Approvals (`AgentInterceptor` & `Approval`)

### 6.1 Four-Stage Stack-Scoped Interceptors (`AgentInterceptor` & `Interceptors`)

Execution flows through four symmetric around-interception stages: `interceptRun → interceptTurn → interceptModel → interceptTool`. Built-in production middleware is collected in `Interceptors`:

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

`Approval` implements `AgentInterceptor` and can be attached globally on `Agent.Builder` or per run via `stream(...).withInterceptor(approval)`:

```java
SignalBus bus = new SignalBus();

Approval approval = Approval.builder(
                Approval.viaSignalBus(
                        bus,
                        req -> {
                            // Forward req.requestId(), req.toolName(), req.arguments(), req.annotations()
                            // to your UI or approval workflow
                        },
                        Duration.ofMinutes(5)))
        .forDestructive() // or .skipReadOnly() / .forTools("bash", "write") / .when(predicate); omit to match all tools
        .build();

// Deliver the human decision from another thread (race-free regardless of await/deliver ordering):
Approval.decide(bus, requestId, Approval.Decision.approved());
// Or approve with rewritten args: Approval.Decision.approvedWithArguments(modifiedArgs)
// Or deny and let the model adapt: Approval.Decision.denied("Invalid arguments")
// Or deny and immediately terminate the run: Approval.Decision.deniedAndTerminate("Operation aborted")
```

---

## 7. Multi-Turn Sessions, Append-Only Tree & Compaction (`AgentSession` & `ji.session`)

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

### 7.2 Append-Only Tree Persistence (`SessionManager` + `JsonlSessionStore`)

All session mutations append immutable entries to JSONL without deleting history. `JsonlSessionStore` preserves unknown entry types (`SessionEntry.Unknown`) for forward compatibility and self-heals truncated trailing crash lines automatically:

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));

try (SessionManager sessions = SessionManager.builder(agent, store)
                .cwd(Path.of(".").toAbsolutePath().toString())
                .modelRegistry(ModelRegistry.of(primaryModel, fastModel))
                .interceptor(SessionInterceptor.aroundCompact((call, next) -> {
                    // Runs before the default summarizer LLM: return Optional.empty() to veto,
                    // or call.withCompaction(custom) to supply a custom summary
                    return next.proceed(call);
                }))
                .onEvent(ev -> {
                    // Started / StateChanged / Compacted / CompactFailed /
                    // TreeNavigated / Forked / Renamed / Reset / Closed
                })
                .build();
        AgentSession session = sessions.open("session-1")) {

    session.run("Option A: design the auth module.");
    String checkpoint = sessions.leafId("session-1");
    session.run("Elaborate on Option A.");

    // 1) Navigate back to checkpoint non-destructively with an optional branch summary
    sessions.navigateWithSummary(session, checkpoint, "Evaluated Option A.", null);
    session.run("Try Option B instead.");

    // 2) Fork a branch into a new independent session
    try (AgentSession forked = sessions.fork(session, checkpoint, "session-1-fork")) {
        forked.run("Explore Option C in the forked session.");
    }

    // 3) Labels, renaming, non-destructive context edits, auxiliary usage accounting, and tree inspection
    sessions.appendLabel("session-1", checkpoint, "auth-checkpoint");
    sessions.rename(session, "Auth module design");
    sessions.appendContextEdit("session-1", checkpoint, null); // null hides target entry from model context
    sessions.appendCustom("session-1", "audit", Map.of("reviewer", "alice"));
    sessions.appendUsage("session-1", "classifier", "openai", "gpt-6-luna", new Usage(120, 20, 0, 0, 0, 140));
    Usage total = sessions.totalUsage("session-1"); // aggregates turns, compactions, branch summaries, subagents & appendUsage
    List<SessionManager.TreeNode> tree = sessions.tree("session-1");
}
```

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

## 8. Sandboxed Workspace Tools, MCP, ACP & Eval (`ji-agent`, `ji-acp`, `ji-eval`)

### 8.1 `Workspace` Plugin

`Workspace` implements `AgentPlugin`, bundling sandboxed tools, resource discovery, and a shared `JsonlSessionStore`:

```java
Workspace ws = Workspace.of(Path.of("./repo"))
        .readOnly()                       // ALL / READ_ONLY / NONE
        .confine(true)                    // default true: blocks traversal and chained/dangling symlink escapes
        .loadResources(true)              // discovers AGENTS.md / CLAUDE.md and .pi/skills or .agents/skills SKILL.md
        .sessionsDirectory(Path.of("./sessions"));

Agent agent = Agent.builder(model)
        .plugin(ws)
        .build();

// Reuse the workspace's shared JsonlSessionStore
try (SessionManager sessions = ws.sessions(agent).build()) {
    // Derive isolated child workspaces (validates identifier safety)
    Workspace tenantWs = ws.resolve("tenant-a");
}
```

`StandardTools` summary:
* **`READ_ONLY`**: `read` (line-sliced text & base64 multimodal image reads), `ls`, `find` (glob matching with hierarchical `.gitignore`/`.ignore` support), `grep` (regex search with hierarchical `.gitignore`/`.ignore`, `glob` filter, `contextLines`, and output bounds).
* **`ALL`** (adds write & shell tools): `write`, `edit` (exact match with unique line-trimmed fallback, CRLF preservation, and unified diff output), `bash` (`/bin/sh -c` execution with progress streaming, timeout, and cancellation kill).

### 8.2 MCP Bridge (`McpPlugin`)

Requires adding `io.modelcontextprotocol.sdk:mcp` to your application dependencies. Supports Stdio and Streamable HTTP transports across both session-based and stateless `2026-07-28` protocols (`Protocol.AUTO` automatic fallback, or `.stateless()` direct `server/discover`), automatic `listTools` pagination, `ToolAnnotations` propagation, automatic demotion to `Exposure.DEFERRED` for tools with provider-hostile parameter names (e.g. `$vectorSearch`), and cumulative output truncation (default 20,000 chars):

```java
try (McpPlugin mcp = McpPlugin.connect(
                McpConnection.ServerConfig.Stdio.of("fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."),
                McpConnection.ServerConfig.Http.withBearerToken("remote", "https://mcp.example.com/mcp", () -> token)
                        .stateless()) // optional: direct stateless MCP 2026-07-28 (default AUTO negotiates)
        .prefixToolNames(true)
        .maxOutputChars(20_000)) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .build();
    System.out.println(agent.run("Inspect the available MCP tools and run a check").text());
}
```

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
* **`RecordingChatModel`**: VCR-style JSONL cassette wrapper (`record`, `replay`, `auto`) freezing LLM replies with `MatchMode.BY_REQUEST` (SHA-256 request fingerprint, concurrency-safe) and `MatchMode.SEQUENTIAL`.
* **`RecordingTools`**: symmetric VCR-style `AgentInterceptor` (`record`, `replay`, `auto`, `.onlyTools(...)`, `.excludeTools(...)`) freezing external tool I/O so new prompts, models, or compaction policies can be evaluated offline against identical real-world snapshots.
* **`Grader`**: composable `@FunctionalInterface` with built-in output graders (`contains`, `matches`, `exactMatch`), tool trajectory graders (`calledTool`, `notCalledTool`, `calledToolsInOrder`, `toolArgumentsMatch`, `noToolErrors`), budget graders (`withinTurns`, `withinTokens`, `withinDuration`), and structured LLM-as-a-Judge (`llmJudge(judgeModel, rubric, passThreshold)`).
* **`Eval`**: concurrent virtual-thread dataset runner (`.target(AgentRunner)` or custom `.task(Function<Eval.Case, AgentResponse>)`) producing `Eval.Report` with ASCII `summary()` (including `cacheHit%`) and `assertPassRate(double)` / `assertAllPassed()`.

```java
Eval.Report report = Eval.suite("support-eval")
        .target(Handoff.from(triage))
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "Accurate and polite"))
        .addCase("refund", "Invoice #42 charged twice", Grader.calledToolsInOrder("transfer_to_billing", "refund"))
        .addCase("faq", "Return policy?", Grader.contains("7 days"))
        .concurrency(4)
        .run()
        .assertPassRate(0.95);
```

---

## 9. Spring Boot 4 Auto-Configuration (`ji-spring-boot-starter`)

Adding `ji-spring-boot-starter` activates `JiAutoConfiguration` and ships `META-INF/spring-configuration-metadata.json` for IDE property completion.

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
      extra-body:
        thinking:
          type: enabled
      reasoning: true
      default-max-tokens: 8192
      context-window: 1000000
      timeout: 60s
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
    max-turns: 50                          # default 50 (0 = unlimited)
    run-timeout: 120s
    max-total-tokens: 0                    # default 0 (0 = unlimited)
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # default true: scans non-@Lazy singleton beans for @Tool methods
  workspace:
    path: ./workspace                      # auto-configures Workspace when ji-agent is on classpath
    tools: read-only                       # none (default) | read-only | all
    confine: true                          # default true
    load-resources: true                   # default true
  session:
    dir: ./sessions                        # auto-configures JsonlSessionStore; otherwise reuses <workspace>/.ji/sessions
    cwd: ./workspace                       # recorded in SessionHeader.cwd; defaults to ji.workspace.path
    compaction:
      enabled: true                        # auto-configures Compactor interceptor bean
      model: reasoner                      # optional summarizer model (defaults to primary model)
      reserve-tokens: 16384
      keep-recent-tokens: 20000
  mcp:
    prefix-tool-names: true                # optional; defaults to true when multiple servers are configured
    max-output-chars: 20000
    servers:
      docs:
        url: https://mcp.example.com/mcp   # auto-infers HTTP transport
        protocol: stateless                # auto (default) | session | stateless
      git:
        command: mcp-git                   # auto-infers STDIO transport
        args: ["--stdio"]
```

### 9.2 Auto-Wiring & Extension Points

1. **Named `ChatModel` beans & `ModelRegistry`**: each `ji.models.<name>` entry registers a `ChatModel` bean named `<name>` (failing fast on bean-name collisions), aggregates all `ChatModel` beans into `ModelRegistry`, and injects ordered `HttpInterceptor` beans into all managed models.
2. **`Agent` aggregation**: automatically collects all `AgentTool<?>`, `AgentInterceptor` (including `Compactor` when `ji.session.compaction.enabled=true`), `AgentPlugin` (including `Workspace` and declarative `McpPlugin` when `ji.mcp.servers.*` is configured), and `AgentEvent.Listener` beans, plus scans non-`@Lazy` singleton beans for `@Tool` methods (CGLIB and JDK proxy safe).
   * **Avoiding circular dependencies**: if a `@Tool`-annotated Spring bean injects `Agent`, mark the injection `@Lazy Agent`, or set `ji.agent.scan-tool-beans=false` and register explicit `@Bean AgentTool<?>` beans.
3. **`SessionManager` auto-wiring**: activates when a single `Agent` and a `SessionStore` exist (auto-closed on context shutdown), wiring all `SessionInterceptor` and `SessionEvent.Listener` beans.
4. **Clean back-off**: when the optional `ji-agent` module or MCP SDK is absent from the classpath, `Workspace`, `JsonlSessionStore`, and `McpPlugin` auto-configurations back off cleanly while `ChatModel`, `Agent`, `Compactor`, and `ModelRegistry` continue working.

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

Run `./mvnw clean verify` to execute all tests and 10 ArchUnit rules ([ArchitectureTest.java](../arch-tests/src/test/java/io/github/bubbletea007/ji/arch/ArchitectureTest.java)):
* `ji-agent-core` forbids `java.nio.file`, `java.io.File`, `ProcessBuilder`, `Runtime`, Spring, MCP SDK, `ji.acp`, `ji.eval`, OkHttp, Kotlin, SLF4J, and Jackson 2; optional add-ons (`ji.agent`, `ji.mcp`, `ji.acp`, `ji.eval`) are strictly mutually independent.
* Public API signatures across all modules (including recursive generic type arguments) never expose `tools.jackson.*` or `io.modelcontextprotocol.*`.
* Zero `internal` packages, zero package cycles, and zero direct `System.out` / `System.err` calls in SDK production code.
