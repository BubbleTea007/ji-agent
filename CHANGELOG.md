# Changelog

All notable changes to `ji-agent` are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.4.0] - 2026-12-14

### Added
- **Pluggable command execution for P3 of the 0.4.x RFC**: `CommandRunner` + `SandboxPolicy` + `CommandRunner.Capabilities`. `StandardTools.bash` now delegates to a runner; the default `CommandRunner.host()` preserves the historical current-user process behaviour. A policy that requires network or filesystem isolation fails closed when the runner cannot enforce it.
- **Explicit threat model**: `docs/security-model.md` documents that `confine=true` covers file tools only, that `bash` is not OS-sandboxed, and that environment scrubbing is a best-effort denylist.
- **0.4.x design RFC**: `docs/v0.4-design.md` freezes the durable suspend/resume contracts, the store SPI, the usage model, and the nine-case crash-injection matrix.
- **Crash-injection harness**: `CrashInjectingSessionStore` + `SessionCrashProbe` bootstrap the matrix rows that are derivable from the session tree today.
- **Lossless usage accounting**: `AgentResponse` exposes `logicalRunId` and `usageBreakdown` keyed by `(source, provider, modelId)`; `Agent.asTool` reports child turns incrementally through a package-private `UsageSink` (no more flattening or lost spend on abort); `Compactor` records the summarizer provider/model in `Compaction.details`; a subagent can now trip the parent `maxTotalTokens` mid-flight.
- **Atomic idle eviction**: `AgentSession` now uses a single `IDLE / RUNNING(run) / CLOSED` lifecycle reference; `evictIfIdle()` never aborts an in-flight run, `SessionManager.evictIfIdle(...)` emits `SessionEvent.Evicted` (not `Closed`), and `History.onEvict()` keeps custom histories source-compatible.
- **Durable suspend/resume state machine**: `SessionCheckpoint` + `SessionEntry.Checkpoint` (composed, not field-copied), `History.checkpointView()/appendCheckpoint()`, and `AgentSession.pendingExecution()/submitActions()/recover()`. `History.appendCheckpoint` now returns `Optional<String>` (last appended entry id or stale) and can append an optional `SessionState.Snapshot` in the same conditional batch; `SessionCheckpoint.View` carries `pendingHandoffTarget`. `Run` seeds turn/handoffs/usage from a checkpoint, executes pending tools before the next model call, applies resumed approval decisions without `RunContext`, preserves unconsumed decisions across re-suspension, and writes `COMPLETED`. External tool results are appended atomically with the `CLAIMED` checkpoint. Suspension is value-driven: `ToolResult.suspended(...)`, with `Approval.durable()`, `Interceptors.suspendOn(...)` and external tools sharing one path; `AgentResponse.isSuspended()` exposes the terminal state without faking a `StopReason`. A normal `run()/stream()/resume()` fails fast with `JiException(SESSION)` while a checkpoint is pending, a tool call is unpaired, a termination marker is unsettled, or a handoff is unresolved; recovery is explicit and returned continuation streams are one-shot. The nine-row crash matrix is covered by `SuspendResumeMatrixTest`, with end-to-end run/evict/reopen/resume and parallel no-cancel coverage in `SuspendResumeE2ETest`.
- **Hardening closeout**: structural branch-local `SessionStore.appendIfLeaf` (null only for an empty session), atomic `[State, CLAIMED/COMPLETED]` recovery for pending handoffs, strict `SessionManager` resolution of pending and persisted handoff agents (fail-fast `INVALID_CONFIG`), pre-write validation for `fork`/`navigate`, `ji.terminate` persistence for error+terminating results, re-suspension decision retention, and eviction events emitted only after releasing stripe locks.
- **Raw checkpoint progress closeout**: `SessionCheckpoint.View` now carries raw `recoveredTurn` / `recoveredUsage` and `SessionLog` scans the raw active branch, so `CLAIMED` recovery counts model turns/usage hidden by compaction plus `Compaction` and `UsageRecord` entries. A `COMPLETED` continuation that starts without a new real user message (for example `stream(List.of())` or a ToolResult-final completion followed by `resume()`) recovers from `(checkpoint, leaf]`; when a new real user message exists, recovery starts after the latest one. In the no-user suffix, idle external `appendUsage / compact` records are indistinguishable from continuation work and join the interval; clean `COMPLETED` remains inert. `pendingExecution()`, `submitActions()`, `recover()`, and `completeTerminal()` share one `withRecoveredProgress(...)` path; `pendingExecution()` no longer reports empty usage for unpaired in-memory assistants. `navigate(session, null)` prevalidates an empty root branch and reuses the resolved target; `SessionManager.appendUsage(...)` rejects running sessions; `Run` fails a recovered handoff count that already exceeds `maxHandoffs`. `BranchSummary.usage` remains excluded from run recovery and is only counted by `SessionManager.totalUsage()`.
- **Workspace sandbox/env convergence**: `StandardTools.all(Path, boolean, CommandRunner, SandboxPolicy)` is the explicit runner/policy composition API; environment inheritance and allowlisting have a single source of truth in `SandboxPolicy`, and invalid capability/policy combinations fail at tool construction rather than being converted into model-visible `ToolResult.error`.
- **P3/P4 closeout**: `Workspace.withCommandRunner(...)` and `withSandboxPolicy(...)` compose the `CommandRunner`/`SandboxPolicy` pair (inherited by `resolve` and passed to `StandardTools.bash`). `SessionManager` adds zero-background-thread eviction primitives: `evictIdleOlderThan(Duration)` for host-driven sweeps and `Builder.maxActiveSessions(int)` for opportunistic oldest-idle eviction on `open`/`fork`; running sessions are never killed.

### Changed
- **`AgentResponse` ABI**: added `logicalRunId`, `usageBreakdown`, and `suspended` record components. Direct constructor callers must add the three arguments; accessor-based callers are unaffected. A fresh run gets a per-run UUID for `logicalRunId`; a resumed run inherits the checkpoint's value.
- **`SessionCheckpoint.View` ABI**: the canonical constructor gained `recoveredTurn` and `recoveredUsage`; the existing 6/7-argument convenience constructors remain and now derive a best-effort turn/model-usage fallback from `messagesAfterCheckpoint`. Histories needing lossless recovery must use the nine-argument canonical constructor. `SessionManager.appendUsage(...)` now rejects active running sessions with `IllegalStateException`; external usage is supported only while the session is not running.

### Migration Notes (0.4.0)

- **`SessionEvent.Evicted`**: new permitted subtype. Existing record components are frozen; exhaustive switches must keep a `default` branch. A switch compiled against 0.3.x will throw `MatchException` when an `Evicted` event arrives. Only `SessionManager` emits it after releasing its stripe lock; direct `AgentSession.evictIfIdle()` does not.
- **Durable API**: `History.appendCheckpoint` returns `Optional<String>` (last appended entry id, or empty when stale) and has a 4-argument overload carrying an optional `SessionState.Snapshot`. `SessionCheckpoint.View` gained `pendingHandoffTarget`, `recoveredTurn`, and `recoveredUsage`; the 6/7-argument convenience constructors remain source-compatible but are best-effort for projected histories. `SessionManager.appendUsage(...)` now fails fast while the active session is running; append external usage only while idle. A recovered handoff count above `maxHandoffs` now fails at resume start.
- **`StandardTools.all`**: the 0.4.0-only 6-argument overload was removed in favour of `all(Path, boolean, CommandRunner, SandboxPolicy)`; the 0.3.0 `all(Path, boolean, boolean, Collection)` overload remains compatible. Environment configuration is read from `SandboxPolicy` only.
- **`AgentResponse`**: the canonical constructor is **public** (not package-private) and gained `logicalRunId`, `usageBreakdown`, and `suspended`. Accessor-based callers are unaffected; direct constructor callers must add the three arguments. `toString()` stays compact and does not dump `usageBreakdown`.
- **Rolling deploy with a shared `SessionStore`**: drain all 0.3.x pods before enabling suspend/resume traffic. Old readers treat `SessionEntry.Checkpoint` as `Unknown` and can append after a checkpoint, bypassing the pending guard.
- **`SessionEntry` / `SessionEvent` evolution**: new capabilities arrive as new subtypes; do not add components to existing records.


## [0.3.0]

### Added
- **Multi-module Java 21 + Spring Boot 4 SDK**: `ji-bom`, `ji-agent-core`, `ji-agent`, `ji-acp`, `ji-eval`, `ji-spring-boot-starter`, `arch-tests`, `examples`.
- **Native JDK `HttpClient` HTTP/2 SSE providers**: OpenAI (Responses API + Chat Completions), Anthropic Messages, and Gemini `generateContent`/`streamGenerateContent`.
- **Core runtime & interceptors (`ji-agent-core`)**: Immutable `Agent` (with injectable `Executor` for context propagation across `completeAsync`/parallel tools and zero-dependency `onError(Consumer<Throwable>)` diagnostic hook), `AgentSession` with native sticky `Handoff`, append-only JSONL session trees (`SessionManager`, `Compactor`), `Interceptors` with the four default around-hooks, `ToolConcurrency` (`AUTO`/`PARALLEL`/`SEQUENTIAL`) for per-tool scheduling, `Timeouts(ttfb, idle, total)` + `RetryPolicy` + multi-backup `ChatModel.withFallback(List)`, `CancellationToken.onCancel` returning idempotent `Subscription`, `BoundedRegex` ReDoS guard, and `ToolSearch` with zero file/process I/O dependencies.
- **Zero-reflection core runtime**: Built-in domain codecs (`Message`, `Content`, `Usage`, `StopReason`, `ThinkingLevel`, `Schema`, `SessionEntry`, VCR cassettes) and all built-in tools (`StandardTools`, `Agent.asTool`, `Handoff`, `ToolSearch`) run completely reflection-free with zero Jackson annotations/MixIns; `AgentTool.of(name, desc, Schema, decoder, handler)` exposes a first-class zero-reflection typed tool factory while retaining `Schema.fromType(Record.class)` and `@Tool` as opt-in convenience bindings.
- **Optional add-ons**: Path-confined `Workspace` & `StandardTools`, optional MCP SDK `McpPlugin`, zero-dependency ACP v1 server (`ji-acp`), and VCR/Grader evaluation harness (`ji-eval`).
- **Immutable value types**: `Usage`, `ModelInfo`, `AgentResponse`, and `AgentResponse.Metrics` are records with value semantics; `ChatOptions` remains a builder-backed final class. `AgentResponse.toString()` deliberately excludes message history.
- **High-risk edge-case test coverage**:
  - SSE retry-before-first-delta handling alongside UTF-8 BOM, SSE comment lines, and multi-byte UTF-8 chunks split across TCP frame boundaries (`ProvidersTest`).
  - Combined sticky `Handoff`, non-destructive `Compactor`, and session tree `fork`/`navigate` verification (`JiSessionTest`).
  - ACP `session/new` client `cwd` persistence and `session/list` `cwd` filtering (`JiAcpTest`).
  - Concurrent `AgentSession` `steer`/`followUp`/`abort` recovery and clean queue drain verification (`AgentCoreTest`).
- **CI & build quality gates**:
  - GitHub Actions CI (`ci.yml`) matrix running `./mvnw -B -ntp clean verify` on Ubuntu (JDK 21 & 25) and Windows (JDK 21).
  - Enforced Javadoc lint (`<doclint>all,-missing</doclint>`) in release profiles, Spotless formatting, ArchUnit architectural/reflection-boundary/split-package checks, and JaCoCo line coverage check (`>= 65%`) in `ji-agent-core`.
- **Production Operations guide**: Added OpenTelemetry/Micrometer `AgentInterceptor` bridging recipe and Multi-Tenant & Security Checklist to both English and Chinese integration guides (`docs/integration-guide.md`, `docs/integration-guide.zh-CN.md`).

### Changed
- **Unified Java fluent API naming**:
  - Mutable builders (`Agent.Builder`, `ChatOptions.Builder`, `AgentTool.Context.Builder`, `SessionManager.Builder`, provider model builders) and single-run handle `AgentStream` use concise noun-style fluent methods (`options(...)`, `tools(...)`, `interceptor(...)`, `cancellation(...)`) without `with*` prefixes.
  - Immutable value objects (`Workspace`, `McpPlugin`, `AgentTool`, `AgentInterceptor.*Call`, `SessionState`) retain `with*` copy-mutators following standard Java `java.time` conventions.
- **Encapsulated multi-argument constructors**: Multi-argument constructors on `Agent`, `AgentTool.Context`, `AgentInterceptor.TurnOutcome`, `AgentInterceptor.{RunCall,TurnCall,ModelCall,ToolCall}`, `SessionInterceptor.{CompactCall,NavigateCall,ForkCall,ResetCall}`, and `ChatOptions` are package-private; the runtime constructs call objects and external code consumes accessors/`withXxx` (`AgentInterceptor.ToolCall.of(...)` is provided only for synthetic/test tool calls). `AgentResponse` and `AgentResponse.Metrics` are records with public canonical constructors. Public types use `builder()` / static factories (`ChatOptions.builder()`, `AgentTool.Context.builder(...)`, `Agent.builder(...)`).
- **Explicit provider namespace & canonical stop reasons**:
  - `Models.compatible(provider, baseUrl, model)` requires an explicit non-blank logical `provider` (avoiding silent `ModelRegistry` key collisions across multiple compatible vendors), and `ModelRegistry.register(...)` fails fast on duplicate keys for distinct model instances.
  - `StopReason` uses consistent lowercase snake_case JSON values (`"tool_use"`) and distinguishes content `REFUSAL` (`"refusal"`) from transport/runtime `ERROR`.
- **API convergence & naming cleanup**:
  - Renamed `ji.ai.Context` → `ji.ai.Prompt` (`ChatModel.Request.prompt()` / `withPrompt(...)`) to eliminate ambiguity with `AgentTool.Context` and `RunContext`; converted `Schema` to an opaque `final class`.
  - **Runtime call frames are identity objects**: `AgentInterceptor.{RunCall,TurnCall,ModelCall,ToolCall}` and `SessionInterceptor.{CompactCall,NavigateCall,ForkCall,ResetCall}` are immutable `final class`es with package-private constructors and no value-semantics `equals`/`hashCode`; `ToolCall.of(...)` covers synthetic/test calls. `Message`, `Content`, `AgentEvent`, and `AssistantEvent` remain sealed records with the documented contract that new capabilities arrive as new subtypes (exhaustive consumers must keep a `default` branch).
  - `Workspace.bashEnvAllowlist(...)` mutators renamed to `withBashEnvAllowlist(...)` for a 100% `with*` immutable style.
  - `ModelCall.COMPACTION_BINDING_KEY` was removed; `Run` injects a package-private `ModelCall.CompactionBinding` directly, eliminating a hidden `RunContext` key.
  - `Schema.ObjectBuilder.property(...)` now owns reflected parameter/property derivation; `Schema.addProperty` and `Schema.unwrapOptional` are package-private and `AgentTools` unwraps `Optional` locally. `Schema` also emits nullable `anyOf` schemas for `Optional<T>` properties and nested `List<Optional<T>>` items.
  - `AgentRunner#stream` / `AgentStream` now document their lazy-handle semantics explicitly: no model call occurs before `complete()` / `completeAsync()`.
  - Replaced `Models.Builder.timeout(Duration)` with explicit three-stage `Timeouts(ttfb, idle, total)` (independent of `HttpRequest.timeout()` JDK 26 semantic changes), enforced `HttpClient.Redirect.NEVER`, and added a configurable 4 MiB SSE frame/line size cap (`maxSseFrameBytes`).
  - `ji-spring-boot-starter` treats `ji-agent` as optional: pure services can use core `ChatModel`/`Agent`/`SessionManager` without pulling workspace/shell tools, while configuring `ji.workspace.path` or `ji.session.dir` without `ji-agent` fails fast at startup with an actionable message. Declarative `ji.mcp.servers.*` fails fast if **either** `io.modelcontextprotocol.sdk:mcp` or `ji-agent` is missing, naming both.
  - New `ji.agent.executor-mode` (`auto` | `spring` | `virtual`): `auto` uses Boot's `applicationTaskExecutor` only when `spring.threads.virtual.enabled=true`; `spring` accepts `applicationTaskExecutor`, then a unique/`@Primary` Executor, and fails with candidate names on ambiguity; `virtual` always uses the core virtual-thread executor.
  - `AgentEvent.MessageUpdate` now carries only the `AssistantEvent` delta; full streaming snapshots remain available lazily via `session.runtimeState().streamingMessage()`.
  - MCP `callTool` now observes `CancellationToken`: a blocked SESSION/STATELESS call is interrupted, cancelled promptly with `JiException(Code.ABORTED)`, and leaves the shared connection reusable; the caller thread's interrupt flag is cleared only when this call installed it.
  - `ChatModel.complete(...)` adds structured-output overloads that accept a `CancellationToken` before `Class<T>`/`TypeToken<T>`.
  - `SessionManager.Builder.onError(Consumer<Throwable>)` routes fault-isolated session-listener failures; without an explicit handler it falls back to `Agent.errorHandler()`, and explicit handlers replace (and compose with each other) that fallback.
  - `Models.Builder.httpClient(HttpClient)` supports caller-managed enterprise TLS/mTLS, custom executors, and proxies. It is mutually exclusive with `httpProxy(...)`, and custom clients must use `HttpClient.Redirect.NEVER` to prevent credential leakage across redirects.
  - `AgentTool.executionMode()` nullable tri-state was replaced by non-null `AgentTool.ToolConcurrency` (`AUTO`, `PARALLEL`, `SEQUENTIAL`); `@Tool` exposes the same `concurrency` attribute.
  - `Compactor` moved to `ji.core` next to `Compaction`; `SessionEntry.Compaction` remains in `ji.session`.
  - Spring Boot auto-configuration split into `JiModelsAutoConfiguration`, `JiWorkspaceAutoConfiguration`, `JiMcpAutoConfiguration`, and `JiAutoConfiguration` (ordered so model/workspace/MCP beans are registered before core `@ConditionalOnBean` checks); `ModelsRegistrar` now uses Spring 7 `BeanRegistrar`, and `JiConfigurationException` + `JiFailureAnalyzer` render missing optional dependencies plus invalid model, executor, and MCP transport configurations with `FailureAnalysis` description/action.
  - `JsonlSessionStore` adds cross-process `FileChannel.lock()` mutual exclusion, opt-in `fsync`, and O(1) mtime-backed `lastUpdatedAt` (used by ACP `session/list`).

### Fixed
- **Windows path & test portability**: Normalized relative paths emitted by `StandardTools` (`find`, `grep`) and `WorkspaceResources` to forward slashes (`/`) across platforms, and made the `JiAgentTest` bash timeout test cross-platform.
- **Session test accessor alignment**: Updated `JiSessionTest` to use `AgentSession.agent()`.
- **Non-2xx error-body bounds**: The stream watchdog and cancellation subscription are now installed immediately after response headers, before status classification, so a stalled 4xx/5xx body is bounded by `idle`/`total` timeouts and aborts on cancellation; mid-body disconnects still preserve the original `AUTH`/`PROVIDER` status classification, and an exception thrown by a `responseObserver` no longer leaks the response stream.
- **JSONL tail self-healing race**: Truncation re-parses the last line under the exclusive `FileLock` and skips truncation when a concurrent writer completed it, preventing loss of a complete entry; empty/whitespace-only files truncate safely.
- **Session-store lock scope**: `JsonlSessionStore` stripe locks are now static and keyed by the normalized session file path, so `withFsync(...)` derivatives and multiple store instances in one JVM serialize consistently; in-process `OverlappingFileLockException` conflicts surface as `JiException(SESSION)` on writes while read-side self-healing stays best-effort.
- **Executor rejection resilience**: Parallel tool submission now degrades gracefully on `RejectedExecutionException` (paired tool events and a skipped result) instead of hanging or aborting the stream.
- **Async run & parallel-guard rejection safety**: `AgentStream.completeAsync()` detaches its linked token and completes the future exceptionally when the executor rejects (and closes the token before rethrowing any other `RuntimeException`/`Error`); `Interceptors.parallelGuard` runs the guard synchronously and short-circuits before the model call when the executor rejects, without clearing the main thread's interrupt flag.
- **State-listener diagnostics**: `AgentSession` now routes failing `StateListener` callbacks to `Agent.onError(...)`, matching the fault-isolated `AgentEvent.Listener` behavior instead of silently swallowing them.
- **Fallback cancellation normalization**: `ChatModel.withFallback(...)` normalizes a `null` `CancellationToken` to `CancellationToken.none()`, matching `withRetry(...)`.

### Security
- `Workspace.of(Path)` defaults to path-confined `ToolsMode.READ_ONLY`; destructive write/edit tools and non-OS-sandboxed `bash` require explicit opt-in (`Workspace.allTools(Path)` or `ji.workspace.tools: all`).
- ArchUnit suite enforces zero `java.nio.file`/`ProcessBuilder`/`Runtime` usage in `ji-agent-core`, zero Jackson/MCP types leaked in public API signatures, zero package cycles, and confines `java.lang.reflect` strictly to opt-in user binding adapters (`Schema`, `TypeToken`, `JsonCodec`, `AgentTools`).
- **Trust boundaries & secret hardening**:
  - Remote MCP tools default to `AgentTool.Annotations.UNTRUSTED` (`readOnly=false`, `destructive=true`, `idempotent=false`, `openWorld=true`), so a malicious server cannot bypass `Approval.skipReadOnly()`/`forDestructive()` or opt into parallel scheduling by claiming `readOnlyHint=true`. Trusted servers can opt in via `McpPlugin.withTrustAnnotations(true)` or `withAnnotationsMapper(...)`.
  - `StandardTools.bash` scrubs sensitive environment variables (`*_API_KEY`, `*_TOKEN`, `*_SECRET`, `*_PASSWORD`, `OPENAI_*`, `ANTHROPIC_*`, `GEMINI_*`, `AWS_*`, etc.) by default with explicit `Workspace.withBashEnvAllowlist(...)` / `withInheritFullBashEnv(...)` opt-in.
  - `JiProperties.ModelProps`, `JiProperties.McpServerProps`, and `McpConnection.ServerConfig.Http`/`Stdio` redact secrets in `toString()`.
  - `BoundedRegex` guards `Schema.validate`, `StandardTools.grep`, and `Grader.matches` against catastrophic ReDoS backtracking.
  - `JsonlSessionStore`, `Workspace.offloadToolOutput`, and confined `StandardTools` enforce POSIX fail-closed `NOFOLLOW_LINKS` symlink rejection.
  - MCP tool annotations apply official MCP defaults (`readOnly=false, destructive=true, idempotent=false, openWorld=true`) when omitted, and ACP `allow_always` caches are scoped by command/target/arguments for high-risk tools.

---

## Migration Guide (0.2.x → 0.3.0)

1. **`AgentStream` fluent methods** (dropped `with*` prefix on mutable run handle):
   - `withOptions(...)` → `options(...)`
   - `withTools(...)` → `tools(...)`
   - `withToolsFrom(...)` → `toolsFrom(...)`
   - `withInterceptor(...)` → `interceptor(...)`
   - `withCancellation(...)` → `cancellation(...)`
2. **Encapsulated multi-arg constructors** (replaced by builders/factories for binary compatibility):
   - `new ChatOptions(...)` → `ChatOptions.builder()...build()` or `ChatOptions.defaults()`
   - `new AgentTool.Context(...)` → `AgentTool.Context.builder(toolCallId, toolName)...build()` or `AgentTool.Context.of(toolCallId, toolName)`
   - `AgentInterceptor.TurnOutcome` is produced by the runtime (package-private constructor). `AgentResponse` / `AgentResponse.Metrics` are records with public canonical constructors.
3. **Workspace skills directory**:
   - Move project-local skills from `.pi/skills/` to `.ji/skills/`.
4. **Core interceptors & tool search**:
   - `Interceptors` and `ToolSearch` are now in `io.github.bubbletea007.ji.core` (`ji-agent-core`), available without adding `ji-agent`.
