# Changelog

All notable changes to `ji-agent` are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.3.0]

### Added
- **Multi-module Java 21 + Spring Boot 4 SDK**: `ji-bom`, `ji-agent-core`, `ji-agent`, `ji-acp`, `ji-eval`, `ji-spring-boot-starter`, `arch-tests`, `examples`.
- **Native JDK `HttpClient` HTTP/2 SSE providers**: OpenAI (Responses API + Chat Completions), Anthropic Messages, and Gemini `generateContent`/`streamGenerateContent`.
- **Core runtime & interceptors (`ji-agent-core`)**: Immutable `Agent` (with injectable `Executor` for context propagation across `completeAsync`/parallel/eager tools and zero-dependency `onError(Consumer<Throwable>)` diagnostic hook), `AgentSession` with native sticky `Handoff`, append-only JSONL session trees (`SessionManager`, `Compactor`), `Interceptors` with explicit `AgentInterceptor.Stage` declarations, `Timeouts(ttfb, idle, total)` + `RetryPolicy` + multi-backup `ChatModel.withFallback(List)`, `CancellationToken.onCancel` returning idempotent `Subscription`, `BoundedRegex` ReDoS guard, and `ToolSearch` with zero file/process I/O dependencies.
- **Zero-reflection core runtime**: Built-in domain codecs (`Message`, `Content`, `Usage`, `StopReason`, `ThinkingLevel`, `Schema`, `SessionEntry`, VCR cassettes) and all built-in tools (`StandardTools`, `Agent.asTool`, `Handoff`, `ToolSearch`) run completely reflection-free with zero Jackson annotations/MixIns; `AgentTool.of(name, desc, Schema, decoder, handler)` exposes a first-class zero-reflection typed tool factory while retaining `Schema.fromType(Record.class)` and `@Tool` as opt-in convenience bindings.
- **Optional add-ons**: Path-confined `Workspace` & `StandardTools`, optional MCP SDK `McpPlugin`, zero-dependency ACP v1 server (`ji-acp`), and VCR/Grader evaluation harness (`ji-eval`).
- **ABI-stable immutable value types**: `ChatOptions`, `AgentResponse`, and `AgentResponse.Metrics` are immutable `public final class`es with package-private canonical constructors while preserving record-style accessors, `equals`/`hashCode`/`toString`, and builder APIs so future fields can be added without binary-breaking constructor changes.
- **High-risk edge-case test coverage**:
  - SSE retry-before-first-delta handling alongside UTF-8 BOM, SSE comment lines, and multi-byte UTF-8 chunks split across TCP frame boundaries (`ProvidersTest`).
  - Combined sticky `Handoff`, non-destructive `Compactor`, and session tree `fork`/`navigate` verification (`JiSessionTest`).
  - ACP `session/new` client `cwd` persistence and `session/list` `cwd` filtering (`JiAcpTest`).
  - Concurrent `AgentSession` `steer`/`followUp`/`abort` recovery and clean queue drain verification (`AgentCoreTest`).
- **CI & build quality gates**:
  - GitHub Actions CI (`ci.yml`) matrix running `./mvnw -B -ntp clean verify` on Ubuntu (JDK 21 & 25) and Windows (JDK 21).
  - Enforced Javadoc lint (`<doclint>all,-missing</doclint>`) in release profiles, Spotless formatting, ArchUnit architectural & reflection-boundary checks, and JaCoCo line coverage check (`>= 65%`) in `ji-agent-core`.
- **Production Operations guide**: Added OpenTelemetry/Micrometer `AgentInterceptor` bridging recipe and Multi-Tenant & Security Checklist to both English and Chinese integration guides (`docs/integration-guide.md`, `docs/integration-guide.zh-CN.md`).

### Changed
- **Unified Java fluent API naming**:
  - Mutable builders (`Agent.Builder`, `ChatOptions.Builder`, `AgentTool.Context.Builder`, `SessionManager.Builder`, provider model builders) and single-run handle `AgentStream` use concise noun-style fluent methods (`options(...)`, `tools(...)`, `interceptor(...)`, `cancellation(...)`) without `with*` prefixes.
  - Immutable value objects (`Workspace`, `McpPlugin`, `AgentTool`, `AgentInterceptor.*Call`, `SessionState`) retain `with*` copy-mutators following standard Java `java.time` conventions.
- **Encapsulated multi-argument constructors**: Multi-argument constructors on `Agent`, `AgentTool.Context`, `AgentInterceptor.TurnOutcome`, `ChatOptions`, and `AgentResponse` are package-private; callers construct them via `builder()` / static factories (`ChatOptions.builder()`, `AgentTool.Context.builder(...)`, `Agent.builder(...)`).
- **Explicit provider namespace & canonical stop reasons**:
  - `Models.compatible(provider, baseUrl, model)` requires an explicit non-blank logical `provider` (avoiding silent `ModelRegistry` key collisions across multiple compatible vendors), and `ModelRegistry.register(...)` fails fast on duplicate keys for distinct model instances.
  - `StopReason` uses consistent lowercase snake_case JSON values (`"tool_use"`) and distinguishes content `REFUSAL` (`"refusal"`) from transport/runtime `ERROR`.
- **API convergence & naming cleanup**:
  - Renamed `ji.ai.Context` → `ji.ai.Prompt` (`ChatModel.Request.prompt()` / `withPrompt(...)`) to eliminate ambiguity with `AgentTool.Context` and `RunContext`; converted `Schema` to an opaque `final class` and made `ModelCall` a pure `record`.
  - Replaced `Models.Builder.timeout(Duration)` with explicit three-stage `Timeouts(ttfb, idle, total)` (independent of `HttpRequest.timeout()` JDK 26 semantic changes), enforced `HttpClient.Redirect.NEVER`, and added a configurable 4 MiB SSE frame/line size cap (`maxSseFrameBytes`).
  - `ji-spring-boot-starter` now brings `ji-agent` directly (with `ji.workspace.tools=NONE` by default so zero file/shell tools are exposed unless opted in) and fails fast at startup if `ji.mcp.servers.*` is configured without `io.modelcontextprotocol.sdk:mcp` on the classpath.
  - `JsonlSessionStore` adds cross-process `FileChannel.lock()` mutual exclusion, opt-in `fsync`, and O(1) mtime-backed `lastUpdatedAt` (used by ACP `session/list`).

### Fixed
- **Windows path & test portability**: Normalized relative paths emitted by `StandardTools` (`find`, `grep`) and `WorkspaceResources` to forward slashes (`/`) across platforms, and made the `JiAgentTest` bash timeout test cross-platform.
- **Session test accessor alignment**: Updated `JiSessionTest` to use `AgentSession.agent()`.
- **Non-2xx error-body bounds**: The stream watchdog and cancellation subscription are now installed immediately after response headers, before status classification, so a stalled 4xx/5xx body is bounded by `idle`/`total` timeouts and aborts on cancellation; mid-body disconnects still preserve the original `AUTH`/`PROVIDER` status classification, and an exception thrown by a `responseObserver` no longer leaks the response stream.
- **JSONL tail self-healing race**: Truncation re-parses the last line under the exclusive `FileLock` and skips truncation when a concurrent writer completed it, preventing loss of a complete entry; empty/whitespace-only files truncate safely.
- **Session-store lock scope**: `JsonlSessionStore` stripe locks are now static and keyed by the normalized session file path, so `withFsync(...)` derivatives and multiple store instances in one JVM serialize consistently; in-process `OverlappingFileLockException` conflicts surface as `JiException(SESSION)` on writes while read-side self-healing stays best-effort.
- **Executor rejection resilience**: Parallel tool submission and eager dispatch now degrade gracefully on `RejectedExecutionException` (paired tool events, no unbounded `completion.take()` wait, and eager fallback to the regular batch) instead of hanging or aborting the stream.
- **Fallback cancellation normalization**: `ChatModel.withFallback(...)` normalizes a `null` `CancellationToken` to `CancellationToken.none()`, matching `withRetry(...)`.

### Security
- `Workspace.of(Path)` defaults to path-confined `ToolsMode.READ_ONLY`; destructive write/edit tools and non-OS-sandboxed `bash` require explicit opt-in (`Workspace.allTools(Path)` or `ji.workspace.tools: all`).
- ArchUnit suite enforces zero `java.nio.file`/`ProcessBuilder`/`Runtime` usage in `ji-agent-core`, zero Jackson/MCP types leaked in public API signatures, zero package cycles, and confines `java.lang.reflect` strictly to opt-in user binding adapters (`Schema`, `TypeToken`, `JsonCodec`, `AgentTools`).
- **Trust boundaries & secret hardening**:
  - Decoupled untrusted tool `Annotations` from local execution trust via `AgentTool.ExecutionPolicy` (`eagerEligible`, `cacheable`, `parallelGuardExempt`); remote MCP tools default to `ExecutionPolicy.CONSERVATIVE` even when claiming `readOnly=true`.
  - `StandardTools.bash` scrubs sensitive environment variables (`*_API_KEY`, `*_TOKEN`, `*_SECRET`, `*_PASSWORD`, `OPENAI_*`, `ANTHROPIC_*`, `GEMINI_*`, `AWS_*`, etc.) by default with explicit `Workspace.bashEnvAllowlist(...)` / `withInheritFullBashEnv(...)` opt-in.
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
   - `AgentResponse` / `AgentResponse.Metrics` / `AgentInterceptor.TurnOutcome` are produced by the runtime (package-private constructors).
3. **Workspace skills directory**:
   - Move project-local skills from `.pi/skills/` to `.ji/skills/`.
4. **Core interceptors & tool search**:
   - `Interceptors` and `ToolSearch` are now in `io.github.bubbletea007.ji.core` (`ji-agent-core`), available without adding `ji-agent`.
