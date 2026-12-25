# Changelog

All notable changes to `ji-agent` are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.6.1] - 2026-12-25

### Fixed
- **VCR record-mode `with*` truncation (`ji-eval`)**: `VcrEngine` now provides `reuseRecord(boolean)` sharing the existing `CassetteIo.Appender` and occurrence counters, so `RecordingTools` (`withMatchMode`, `withOnlyTools`, `withExcludedTools`) and `RecordingChatModel` (`withMatchMode`) append without truncating earlier entries when staying in `RECORD` mode (while `AUTO` continues to re-evaluate cassette existence and switch to `REPLAY` once recorded).
- **`SessionStore` header-persistence contract Javadoc (`ji.session`)**: Clarified on `SessionStore`, `writeHeader`, and `updateHeader` that default implementations are no-ops, so production stores persisting `title`, `cwd`, `parentSessionId`, or `metadata` (or supporting `SessionManager.rename` on inactive sessions) must override them.

## [0.6.0] - 2026-12-25

### Added
- **OpenAI Responses stateless reasoning round-trip (`ji.ai`)**: `OpenAiResponsesProtocol` now requests `include: ["reasoning.encrypted_content"]` when reasoning is enabled, captures `encrypted_content` and AAIF Open Responses plaintext `content` (plus `id` and `summary`) from `response.output_item.done` into `Content.Thinking`, and replays same-provider reasoning items chronologically in `mapInput` (ignoring Chat Completions `reasoning_content` and foreign-provider thinking blocks).
- **Mid-batch steering interruption (`ji.core`)**: `ToolBatch` now checks `AgentSession.hasPendingSteering()` between sequential calls and between parallel-barrier segments (`i > 0`), skipping remaining unstarted calls with balanced `ToolExecutionStart`/`ToolExecutionEnd` events and `"Skipped due to queued user message."` tool results so queued steering takes effect immediately on the next turn without starving `QueueMode.ONE_AT_A_TIME` or interrupting explicitly approved durable resumes.
- **Two-stage `Compactor` with real `Usage` anchor calibration (`ji.middleware`)**: `Compactor` now calibrates `estimateTokens(Prompt)` / `shouldCompact(Prompt, int)` using the last non-error `Message.Assistant` real `Usage` (with stale pre-compaction anchor guards), adds Stage 1 ephemeral old `ToolResult` text pruning (`DEFAULT_PRUNE_MIN_CHARS = 1_000`, configurable via `withToolResultPruning(int)`) before escalating to Stage 2 LLM summarization or overflow recovery, uses a structured identifier-preserving summary prompt, and skips automatic threshold summarization when the prefix has no completed assistant turn (avoiding wasted summaries on fresh tool-output spikes).
- **AAIF `agentskills.io` validation hardening (`ji-skills`)**: `SkillFrontmatter` now accepts lowercase Unicode alphanumeric skill names with NFKC-normalized directory matching, emits warnings for omitted `name` frontmatter (directory fallback) and unknown top-level frontmatter fields (enforced under `strictValidation(true)`).
- **MCP `ResourceLink` & `outputSchema` compliance (`ji-mcp`)**: `SdkMcpConnection` now maps `ResourceLink` blocks across both `SESSION` and `STATELESS` (`2026-07-28`) protocols and populates optional `McpConnection.ToolDef.outputSchema`; `McpPlugin` validates non-error `structuredContent` against `outputSchema` when declared.

### Changed
- **Public API style consistency (`ji.ai`, `ji.core`, `ji-workspace`, `ji-mcp`, `ji-acp`, `ji-eval`)**:
  - Converted high-evolution types `AgentResponse` (also dropping the legacy 0.3.x 7-arg constructor), `RunPolicy`, `RetryPolicy`, and `SandboxPolicy` from `record` to `public final class` with non-public constructors, identical accessors, `with*` methods, and value-based `equals`/`hashCode`/`toString`.
  - Replaced all `Optional` method parameters in `StandardTools` (`read`, `ls`, `find`, `grep`, `bash`) with nullable `Integer`/`String`, guarded by ArchUnit rule #15 (`noPublicMethodsAcceptOptionalParameters`).
  - Converted `AcpClient.McpServerSpec` from a flat 7-field `record` into `sealed interface McpServerSpec permits Stdio, Http` with `SecretRedactor`-masked `toString()`.
  - Unified naming conventions: `RecordingTools.withOnlyTools(...)` / `withExcludedTools(...)` (replacing `onlyTools`/`excludeTools`), instance wither `McpConnection.ServerConfig.Http.withBearerToken(Supplier<String>)` (replacing the static 3-arg factory), and `AgentSession.steeringMode()` / `setSteeringMode(QueueMode)` & `followUpMode()` / `setFollowUpMode(QueueMode)` (replacing fluent bare-name setters).

### Removed
- **`CLAUDE.md` discovery (`ji-workspace`)**: `WorkspaceResources` now loads only the standard AAIF `AGENTS.md` context file.
- **Built-in Micrometer `Observation` auto-configuration (`ji-spring-boot-starter`)**: Removed `ObservationConfiguration` (`jiObservationInterceptor`) and `ji.agent.observation.*` (`JiProperties.ObservationProps`). Register a custom `@Bean AgentInterceptor` to emit Micrometer, OpenTelemetry, or custom metrics matching your own naming and cardinality rules.
- **`SignalBus`, thin policy helpers, and redundant `Approval` factories (`ji.core`, `ji.middleware`)**: Removed `SignalBus`, `Interceptors.toolPolicy`, `requireBefore`, `verifyBeforeFinish`, and `escalateModel`, deduplicated `Approval.Decision.approvedWithArguments(...)` into `Approval.Decision.approved(Map<String, ?>)`, and removed `Approval.Builder.durable()` (use `Approval.durable()` or `Approval.builder(nonNullHandler)`). Compose domain-specific rules directly with `AgentInterceptor.guardTool`, `afterTurn`, and `beforeModel` / `aroundModel`.
- **Legacy `Workspace` env getters (`ji-workspace`)**: Removed `Workspace.inheritFullBashEnv()` and `Workspace.bashEnvAllowlist()`; read these settings via `Workspace.sandboxPolicy()` (`inheritEnvironment()` / `environmentAllowlist()`).
- **`ChatModel.dynamic(...)` (`ji.ai`)**: Removed the static routing helper (whose fixed `defaultInfo` could diverge from the routed model). Use `AgentInterceptor.beforeModel(call -> call.withModel(...))` inside `Agent`, or implement the 2-method `ChatModel` interface directly for standalone hot-swapping/routing.

## [0.5.1] - 2026-12-24

### Fixed
- **`JsonlSessionStore` on Windows / non-POSIX filesystems (`ji-workspace`)**: `createPrivateFile(...)` now falls back to `Files.createFile(file)` when `PosixFilePermissions` throws `UnsupportedOperationException` (matching `ensureDirectory()`), and `updateHeader(...)` opens temporary rewrite files with `StandardOpenOption.CREATE`. Fixes `NoSuchFileException` during `updateHeader` / `SessionManager.rename` on Windows NTFS.

## [0.5.0] - 2026-12-24

### Added
- **8-implementation-module pure star topology + zero-source `ji-agent` umbrella**: Separated local filesystem tools + crash-healing JSONL persistence (`ji-workspace`, package `ji.workspace`, containing `Workspace`, `StandardTools`, `CommandRunner`, `SandboxPolicy`, and `JsonlSessionStore`) and `agentskills.io` `SKILL.md` discovery (`ji-skills`, package `ji.skills`, backed by `org.snakeyaml:snakeyaml-engine` 3.0+) into mutually independent star modules around `ji-agent-core`. Kept `ji-agent` as a zero-source convenience umbrella aggregating `ji-agent-core` + `ji-workspace` + `ji-skills`. Upgraded ArchUnit to 14 rules verifying zero split packages, pure star isolation, and zero third-party API leakage (including `org.snakeyaml.*`).
- **Trusted per-run `RunContext` entry & parent-to-child propagation**: `AgentStream.context(Key<T>, T)` and `AgentStream.inheritContext(RunContext)` seed per-request business attributes (such as `tenantId`, `userId`, or auth principals) without relying on `ThreadLocal`. `RunContext.Key.of(...)` keys propagate automatically across parallel virtual-thread tool batches, `Agent.asTool(...)`, and async `Subagents` (`spawn_agent` + continuation), while `RunContext.Key.local(...)` isolates per-run middleware state (`Interceptors`, `Skills`, `Subagents`, `CodeMode`, `Run`). `@Tool` methods now also accept `RunContext` directly as an injected parameter alongside `AgentTool.Context`.
- **Native PDF/document blocks & zero-config MIME auto-detection (`Content`)**: Added `Content.Document(data, mimeType, filename)` and unified `Content.image(...)`, `Content.pdf(...)`, and `Content.document(...)` factories over `byte[] bytes` and `String source` (base64, `data:` URI, or `http/https/gs` URL). Automatically detects PNG/JPEG/GIF/WebP/`%PDF-` magic bytes, `data:` MIME headers, and common document/image extensions across OpenAI (Responses `input_file`/`input_image` & Chat Completions `file`/`image_url`), Anthropic (`document`/`image` base64 & URL), Gemini (`inlineData`/`fileData`), `JsonCodec`, `Compactor`, and `CodeMode`.
- **Multi-turn & production JSONL regression replay (`ji-eval`)**: Added `SessionReplay` (`fromJsonl`, `fromPath`, `fromEntries`) with compaction-aware projection, turn/entry slicing (`sliceLastTurn`, `sliceAtTurn`, `sliceAtEntry`), and thread-safe zero-side-effect tool replay interceptors (`toolInterceptor()` strict fail-closed and `toolInterceptorWithFallback()`). Upgraded `Eval.Case` to carry optional prior `List<Message> history` and multimodal `Message.User input`, executed in isolated transient sessions by `Eval.SuiteBuilder.target(Agent)` so graders evaluate only the replayed turn.
- **Explicit provider mode & canonical JSON APIs (`ji.ai`)**: Added `Models.openaiResponses(model)` / `Models.openaiChat(model)` explicit protocol factories and `JsonCodec.writeCanonical(Object)` for deterministic key-sorted serialization (while keeping `JsonCodec.write(Object)` insertion-ordered for performance).
- **Kernel accounting, policy locking & annotation helpers (`ji.core`, `ji.session`)**: Extracted package-private `RunPolicy` & `RunAccounting` to lock outer run budgets, timeouts, execution mode, and `Executor` across `Handoff` transitions; added `AgentTool.withAnnotations(Annotations)` and `SessionEntry.projectMessages(List<SessionEntry>)`.
- **Incremental usage reporting (`ji.core`, `ji.middleware`)**: Added public `UsageReporter`, `AgentTool.Context.usageReporter()`, and `AgentStream.usage(UsageReporter, String)` so background tools and async `Subagents` report usage on the owning run as it is recorded. Sources are stored relative to each run and qualified once per nesting layer (`Agent.asTool`, `Subagents`, ordinary tools), enabling mid-flight parent `maxTotalTokens` trips without awaiting, live `TaskSnapshot.usage()`, exact failed/cancelled-turn accounting, and lossless nested `usageBreakdown` keys (including `await_agent` provider/model attribution).
- **Spring Boot 4 auto-configuration enhancements (`ji-spring-boot-starter`)**: Five top-level `@AutoConfiguration` classes (`JiModelsAutoConfiguration`, `JiWorkspaceAutoConfiguration` hosting both `Workspace` and `JsonlSessionStore`, `JiSkillsAutoConfiguration`, `JiMcpAutoConfiguration`, `JiAutoConfiguration`) plus `McpPluginBuilderCustomizer`, shared `JiConditions`, `ji.agent.observation.enabled` toggle with `@Order(Ordered.HIGHEST_PRECEDENCE)` and `ObservationAutoConfiguration` ordering, numbered virtual-thread factory wrapping Spring `TaskDecorator` beans, and positive/range validation in `JiProperties`.

### Changed
- **LLM protocol split & exhaustive thinking/usage semantics (`ji.ai`)**: Split `OpenAiProtocols` into standalone `OpenAiChatProtocol` and `OpenAiResponsesProtocol` (sharing pure helper `ProtocolSupport`); mapped all 7 `ThinkingLevel` values exhaustively across OpenAI, Anthropic, and Gemini; unified Gemini `Usage.output()` to `candidatesTokenCount + thoughtsTokenCount` so `Usage.output()` consistently represents total billable output tokens across all providers; aligned `BoundedRegex` timeouts onto `JiException(Code.TIMEOUT)`; removed `Models.Builder.modelInfo(...)` (use dedicated setters) and restricted default official-host API key fallback to HTTPS endpoints.
- **Session lifecycle, recovery & middleware simplification (`ji.core`, `ji.session`, `ji.middleware`)**:
  - Replaced eager/mutating resume flows with pure lazy, zero-side-effect `AgentSession.resume()` / `resume(ResumeInput)` streams; added `Mutating` lifecycle state so `switchAgent`, `fork`, `close`, and `run` serialize atomically without race conditions.
  - Inverted `SessionStore` abstract core to batch operations (`loadSession`, `appendAll`, `delete`, `listIds`) with `load`/`loadHeader`/`append` as default delegators; extracted `InMemorySessionStore`; folded `SessionTape` into `SessionLog`.
  - Added `AgentSession.ResumeInput` convenience factories (`approve`, `deny`, `denyAndTerminate`, `decisions`, `toolResults`) and removed redundant `AgentSession.evictIfIdle()` and `SessionManager.open(..., listener)` overloads.
  - Added `AgentTool.isSynthetic()` so `StructuredOutput` and internal tools are cleanly exempted from `Approval`, `toolPolicy`, and `softLanding` without hardcoded name checks.
  - Tightened `Interceptors.cacheReadOnlyTools(...)` to cache only tools marked `readOnly && idempotent && !openWorld`.
  - Simplified `Subagents` from 4 tools to 3 (`spawn_agent`, `await_agent` with `timeout_seconds=0` non-blocking status snapshot, `cancel_agent`) backed by `sealed TaskState`, non-idempotent `await_agent`, and bounded thread-joining `shutdownAll()`.
  - Made `SessionManager.rename(...)` O(1) header-only for inactive sessions.
- **Spring Boot 4 & optional module hardening**:
  - Removed the redundant `@Scope("prototype") Agent.Builder` bean in `JiAutoConfiguration` (derive per-request variants via `agent.toBuilder()`).
  - Hardened `AnnotatedToolRegistrar` (`Ordered.LOWEST_PRECEDENCE`, `ScopedProxyUtils` skipping, explicit `WARN` logging for skipped `@Lazy`/`@RequestScope` beans).
  - Hardened `JsonlSessionStore` (dedicated `<id>.jsonl.lock` cross-process lock file surviving atomic rename, `0600` temp permissions + dir fsync, chunked `ByteBuffer` copy loop, shared/exclusive lock separation for tail self-healing).
  - Hardened `SdkMcpConnection` (narrow protocol-rejection allowlist for `Protocol.AUTO` fallback, transport cleanup on build failure, `HttpClient.Redirect.NEVER`, aligned header override, fail-fast `ensureOpen()`), `McpPlugin` (strict tool-name regex, skip non-schema keys, `maxOutputChars` validation), and `McpConnection.ServerConfig.Http` URI validation.
  - Hardened `GraalJsRuntime` / `CodeMode` / `CodeModePrelude` (terminal error precedence, independent nested `ABORTED` promise rejection, race-free virtual-thread registration, frozen `globalThis`, `Object.create(null)` internal maps, `finished` guards, separate image output budget, bounded tool metadata cache, JS identifier disambiguation).
  - Hardened `AcpRpc` / `AcpServer` / `AcpClient` (16 MiB line limit, reader-loop `promptInFlight`/`activeCancel` reservation, async `session/cancel` dispatch, load I/O outside `computeIfAbsent`, `RpcException -> JiException` translation, `cwd`-scoped command approval).
  - Hardened `Eval` / `Grader` / `SessionReplay` / `VcrEngine` (cancellation propagation, `AgentSession` concurrency guard, XML escaping + truncated `<tool_outputs>`, optional `ChatOptions` judge overload, sequential hashing skip, replay engine reuse, fail-fast `Handoff` serialization).
- **`Eval.Case` ABI (pre-1.0 simplification)**: Canonical record components are now `(name, history, input, expected, metadata, graders)` where `input` is `Message.User` (use `inputText()` for plain text; `Case.of(name, String, ...)` factories remain concise).
- **`McpConnection.ServerConfig`**: Removed legacy 5-argument pre-0.4 constructors on `Stdio` and `Http` (use `of(...)` fluent factories or the 6-argument canonical constructors with `Protocol`).
- **MCP SDK 2.2 warning cleanup**: Migrated `SdkMcpConnection` to `McpSchema.Implementation.builder(...).build()` and `addHttpRequestCustomizer(...)`, eliminating all compiler deprecation warnings in `src/main`.

### Fixed
- OpenAI Chat Completions and Responses APIs now preserve `refusal` payloads and map `content_filter` / `incomplete` stop reasons accurately.
- `Subagents` reports child turns to the parent run incrementally instead of waiting for `await_agent`, so unawaited, failed, and cancelled background tasks are budgeted and included in `AgentResponse.usage()/usageBreakdown()`; nested `Agent.asTool` + `Subagents` + tool usage keys no longer collapse or lose outer prefixes.
- `AgentSession.waitForIdle()` now waits for `Mutating` exclusive sections (`fork`/`compact`/`reset`) and returns immediately when called from the owning run or exclusive-access thread to avoid self-deadlock.
- `JiSkillsAutoConfiguration` wraps invalid `ji.workspace.path` values in `JiConfigurationException` for consistent startup diagnostics.
- `SessionCheckpoint.View.tailKind(...)` skips synthetic `Compaction.summaryMessage(...)` blocks so in-memory sessions or `SessionReplay` slices containing only a compaction summary are classified as `IDLE` instead of `INTERRUPTED`.
- Fixed Javadoc doclint errors in `ji-workspace` and ensured zero-source umbrella `ji-agent` attaches valid `-sources.jar` and `-javadoc.jar` artifacts under `-Pgithub-packages` / `-Prelease`.

### Migration Notes (0.5.0)
- **Package moves (star topology)**:
  - `io.github.bubbletea007.ji.agent.{Workspace, StandardTools, CommandRunner, SandboxPolicy, JsonlSessionStore}` → `io.github.bubbletea007.ji.workspace.*` (module `ji-workspace`, or `ji-agent` umbrella).
  - `io.github.bubbletea007.ji.middleware.{Skill, Skills}` & `io.github.bubbletea007.ji.agent.SkillSources` → `io.github.bubbletea007.ji.skills.*` (module `ji-skills`, or `ji-agent` umbrella).
- **Removed APIs / replacements**:
  - `ji-session-jsonl` merged into `ji-workspace` → import `io.github.bubbletea007.ji.workspace.JsonlSessionStore`; `JiSessionJsonlAutoConfiguration` folded into `JiWorkspaceAutoConfiguration`.
  - `SessionStore` custom implementations must implement `loadSession`, `appendAll`, `delete`, `listIds` (instead of `load`/`append`/`delete`/`listIds`).
  - `AgentSession.evictIfIdle()` removed → use `AgentSession.close()`.
  - `SessionManager.open(id, listener)` / `open(id, cwd, listener)` removed → use `open(id)` / `open(id, cwd)`.
  - `@Scope("prototype") Agent.Builder` Spring bean removed → inject singleton `Agent` and call `agent.toBuilder()`.
  - `Subagents.POLL_TOOL_NAME` (`poll_agents`) removed → call `await_agent` with `timeout_seconds = 0`.
  - `BoundedRegex.RegexTimeoutException` removed → catch `JiException` with `Code.TIMEOUT`.
  - `Models.Builder.modelInfo(...)` removed → configure `contextWindow(...)`, `defaultMaxTokens(...)`, `reasoning(...)` directly.
  - `JsonCodec.write(...)` no longer globally sorts keys → call `JsonCodec.writeCanonical(...)` where deterministic key ordering is required.
- **`Content.Document`**: New permitted subtype of `Content`; exhaustive switches on `Content` must handle `Content.Document` or keep a `default` branch.
- **`Eval.Case`**: Callers accessing `evalCase.input()` now receive `Message.User` (call `evalCase.inputText()` for `String` or pass `List.of(evalCase.input())` to `AgentRunner.run(...)`).
- **`RunContext.Key`**: Custom middleware storing per-run internal state should switch from `RunContext.Key.of(...)` to `RunContext.Key.local(...)` so internal state does not leak into nested child runs.

## [0.4.0] - 2026-12-17

### Added
- **Agent Skills progressive disclosure (`agentskills.io` `SKILL.md`)**: `Skill` & `Skills` (`AgentPlugin` in `ji.middleware`, zero core backdoors) implementing 3-tier disclosure (L1 compact `<available_skills>` XML catalog or zero-dependency BM25 `search_skills`, L2 on-demand `activate_skill`, L3 conditional `read_skill_resource`), optional `/skill:<name>` slash command expansion, `SkillSources` (`workspace`, `directory`, `userHome`, exploded/JAR `classpath`) in `ji-agent`, and Fat-JAR-capable `SpringSkillSource` + `ji.skills.*` properties in `ji-spring-boot-starter`.
- **Sandboxed Code Mode (`ji-codemode`)**: standalone optional module backed by GraalJS Community 25.6+ (MIT / UPL-1.0, completely isolated behind package-private `GraalJsRuntime`) exposing `CodeMode` (`AgentPlugin`) and `CodeSandbox`. Wraps tools as `Exposure.DEFERRED`, renders compact TypeScript tool declarations, executes ES2024 scripts with concurrent `Promise.all` Virtual-Thread dispatch, statement/timeout/output budgets, prototype lockdown, atomic JSON `store()`/`load()`, and full end-to-end cancellation propagation via `AgentTool.Context.callTool(name, args, CancellationToken)`.
- **Zero-dependency async background `Subagents`**: `Subagents` (`AgentPlugin` in `ji.middleware`) providing `spawn_agent`, `await_agent` (`ALL`/`ANY`), `poll_agents`, and `cancel_agent` on Java 21 Virtual Threads with structured-concurrency orphan shutdown, multi-turn subagent session continuation, concurrency/spawn caps, and single-count token usage roll-up.
- **Route B showcase & benchmark examples**: `FullStackCodingAgentExample` (combining `Workspace`, `Skills`, `CodeMode`, `Subagents`, `Compactor`, and `AcpServer`) and offline zero-API-key `CodeModeEvalBenchmarkExample` (`ji-eval` measuring 99.8% context reduction on an 8-service log audit).
- **Pluggable command execution for P3**: `CommandRunner` + `SandboxPolicy` + `CommandRunner.Capabilities`. `StandardTools.bash` delegates to a runner; the default `CommandRunner.host()` preserves the historical current-user process behaviour. A policy that requires network or filesystem isolation fails closed when the runner cannot enforce it.
- **Explicit threat model**: `docs/security-model.md` documents that `confine=true` covers file tools only, that `bash` is not OS-sandboxed, and that environment scrubbing is a best-effort denylist.
- **0.4 design RFC**: `docs/v0.4-design.md` freezes the single-checkpoint recovery contract, tool control plane, store SPI, and acceptance matrix.
- **Crash-injection harness**: `CrashInjectingSessionStore` + `SessionCrashProbe` exercise recovery facts derivable from the raw session tree.
- **Lossless usage accounting**: `AgentResponse` exposes `logicalRunId` and `usageBreakdown` keyed by `(source, provider, modelId)`; `Agent.asTool` reports child turns incrementally through a package-private `UsageSink`; `Compactor` records the summarizer provider/model in `Compaction.details`; a subagent can trip the parent `maxTotalTokens` mid-flight.
- **Atomic idle eviction**: `AgentSession` uses a single `IDLE / RUNNING(run) / CLOSED` lifecycle reference; `evictIfIdle()` never aborts an in-flight run, `SessionManager.evictIfIdle(...)` emits `SessionEvent.Evicted`, and `History.onEvict()` keeps custom histories source-compatible.
- **Single-checkpoint durable recovery**: `SessionCheckpoint` + `SessionEntry.Checkpoint` (composed, not field-copied) is the only control-plane entry. `SessionEntry.State(activeAgent)` carries handoff state directly; terminating batches flush `[ToolResults..., Checkpoint(COMPLETED)]` through one conditional `appendIfLeaf`; `appendCheckpoint(expectedLeafId, checkpoint[, toolResults])` flushes pending headers and writes results before the checkpoint. `SessionCheckpoint.View` is a slim raw-branch view (`tailKind`, `sealedByCompletedCheckpoint`, `unpairedToolCalls`, raw progress) with `History.checkpointView()` defaulting to `SessionCheckpoint.View.fromMessages(snapshot())`; `RunRecovery` classifies `IDLE / SUSPENDED / INTERRUPTED` and `resumeMode` (`DIRECT / DRAIN_QUEUED / REJECT`). `AgentSession.pendingExecution()/submitActions()/recover()` plus `resume()` gate continuation without appending duplicate user messages; `PendingPhase` exposes `SUSPENDED / INTERRUPTED`. Branch-local `SessionStore.appendIfLeaf(...)` claims, one-shot continuation streams, `SessionManager.openExisting(...)`, and `SessionStore.SessionData/loadSession(...)` single-read loading are included. Persistence is best-effort prefix preservation and tool recovery is at-least-once (no exactly-once or cross-host fencing promise).
- **Typed tool control plane**: `ToolResult` carries a sealed `Effect` (`None / Suspend / Terminate / Handoff`) while `details` stays an opaque business payload; `ToolBatch` returns `BatchResult(Usage, BatchOutcome)` with explicit priority `Failed > Handoff > Terminated > Suspended > Completed`; `ToolCatalog` is the single model/callable projection with same-name HIDDEN/DEFERRED shadowing and explicit DEFERRED activation.
- **Public primitives and API cleanup**: `SecretRedactor` centralizes config/MCP/HTTP diagnostic redaction and command environment scrubbing with case-insensitive allowlists; `CancellationToken` adds `await`, `awaitAndCancel`, and state-locked `runInterruptibly`; `HttpInterceptor.Call` is a final class with redacted `toString()`; `ChatModel.complete` is reduced to four orthogonal entries plus two `Class<T>` delegates. `JsonCodec.write` already sorts map keys deterministically, so no duplicate `writeCanonical` API was added.
- **Workspace sandbox/env convergence**: `StandardTools.all(Path, boolean, CommandRunner, SandboxPolicy)` is the explicit runner/policy composition API; environment inheritance and allowlisting have a single source of truth in `SandboxPolicy`, and invalid capability/policy combinations fail closed.
- **P3/P4 closeout**: `Workspace.withCommandRunner(...)` and `withSandboxPolicy(...)` compose the runner/policy pair (inherited by `resolve` and passed to `StandardTools.bash`). `SessionManager` adds zero-background-thread eviction primitives: `evictIdleOlderThan(Duration)` for host-driven sweeps and `Builder.maxActiveSessions(int)` for opportunistic oldest-idle eviction on `open`/`fork`; running sessions are never killed.

### Changed
- **`AgentResponse` ABI**: added `logicalRunId`, `usageBreakdown`, and `suspended` record components. The 7-component 0.3.x constructor remains source-compatible (defaulting `logicalRunId=null`, `usageBreakdown=Map.of()`, `suspended=false`); only callers targeting the 10-component canonical constructor supply the three arguments.
- **Durable API**: `History.appendCheckpoint` is `appendCheckpoint(expectedLeafId, checkpoint[, toolResults])`; `recordHandoff`/`recordTermination` are removed. `SessionCheckpoint.View` fields are `leafId / checkpoint / tailKind / sealedByCompletedCheckpoint / unpairedToolCalls / recoveredTurn / recoveredHandoffs / recoveredUsage`; `messagesAfterCheckpoint`, `terminatedAfterAssistant`, `handoffPending`, `pendingHandoffTarget`, and compatibility constructors were removed. Legacy `ji.handoff` / `ji.terminate` custom entries are treated as opaque custom data.
- **Tool and primitive APIs**: `ToolResult` constructor/factories use `Effect`; `withTerminating` is replaced by `withEffect`. `AgentTool.ToolCaller` / `AgentTool.Context` add `callTool(name, args, CancellationToken)` for scoped nested cancellation. `StandardTools` environment overloads and `Workspace.withInheritFullBashEnv` / `withBashEnvAllowlist` were removed; configure `SandboxPolicy` directly. `WorkspaceResources` is internalized as package-private in `ji-agent` (use `Workspace.skills()` and `SkillSources`, scanning `.agents/skills`).
- **Spring/MCP/ACP defaults**: Spring consumes custom `CommandRunner`/`SandboxPolicy` beans in `JiWorkspaceAutoConfiguration`; `ji.mcp.max-output-chars=0` disables truncation; compaction model errors name `ji.session.compaction.model`; ACP `session/load` uses one `loadSession` read and the default version fallback is `dev`.

### Fixed
- `JsonlSessionStore.updateHeader` now falls back to rewriting the verified temporary file into the already-locked `FileChannel` when `Files.move` fails on Windows mandatory file locks (`AccessDeniedException` / `FileSystemException`), keeping exclusive cross-process locking intact across Linux, macOS, and Windows.
- Empty `recover()` no longer writes a `CLAIMED` checkpoint; `recover()` reuses one inspection view (`leafId`) instead of re-reading and breaking CAS.
- `SessionLog.appendCheckpoint` flushes pending headers and writes results before the checkpoint; JSONL tail self-healing uses 4 KiB reverse block scans instead of per-byte reads.
- Tool results buffered from the first `Effect.Terminate` are flushed before a `BatchOutcome.Failed` terminal error is thrown; every call emits exactly one `ToolExecutionEnd` even when parallel suspended siblings are converted to skipped.
- `ToolCatalog` fully shadows same-name HIDDEN/DEFERRED tools while preserving explicit DEFERRED activation through session filters and `ModelCall` overrides.

### Migration Notes (0.4.0)

- **`SessionEvent.Evicted`**: new permitted subtype. Existing record components are frozen; exhaustive switches must keep a `default` branch. A switch compiled against 0.3.x will throw `MatchException` when an `Evicted` event arrives. Only `SessionManager` emits it after releasing its stripe lock; direct `AgentSession.evictIfIdle()` does not.
- **Durable API**: `History.appendCheckpoint` takes `expectedLeafId, checkpoint[, toolResults]` and returns `Optional<String>` (checkpoint entry id, or empty when stale). `SessionManager.appendUsage(...)` rejects running sessions. A recovered handoff count above `maxHandoffs` fails at resume start.
- **`StandardTools.all`**: use `all(Path, boolean, CommandRunner, SandboxPolicy)`; environment configuration is read from `SandboxPolicy` only.
- **`AgentResponse`**: the canonical constructor is **public** and gained `logicalRunId`, `usageBreakdown`, and `suspended`. `toString()` stays compact and does not dump `usageBreakdown`.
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
