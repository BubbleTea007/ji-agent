# Spring Boot 4 Configuration Reference (`ji.*`)

**English** | [简体中文](spring-properties.zh-CN.md) | [Docs Home](../README.md)

Complete property reference for `ji-spring-boot-starter` (`JiProperties`), backed by IDE autocomplete metadata (`META-INF/spring-configuration-metadata.json`) and actionable startup diagnostics (`JiFailureAnalyzer`).

---

## 1. Complete `application.yml` Example

```yaml
ji:
  models:
    reasoner:
      type: openai                         # openai (default) | anthropic | gemini
      provider: deepseek                   # Logical provider key in ModelRegistry
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro               # Required
      api-mode: chat-completions           # responses (default on api.openai.com) | chat-completions
      reasoning: false
      default-max-tokens: 8192
      context-window: 128000
      headers:
        x-tenant: acme
      extra-body: {}
      ttfb-timeout: 60s                    # Default 60s (0s disables)
      idle-timeout: 120s                   # Default 120s (0s disables)
      # total-timeout: 10m                 # Optional end-to-end deadline
      max-sse-frame-bytes: 4MB             # Minimum 1KB, default 4MB
      http-proxy: ""
      max-retries: 2                       # Stream-safe retries (default 0)
      primary: true                        # Marks @Primary when multiple models exist
  agent:
    model: reasoner                        # Bean name or provider/modelId
    system-prompt: "You are a helpful engineering assistant."
    # thinking-level: medium               # off | minimal | low | medium | high | xhigh | max
    tool-execution-mode: parallel          # parallel (default) | sequential
    executor-mode: auto                    # auto (default) | spring | virtual
    max-turns: 50                          # Default 50 (0 = unlimited)
    max-handoffs: 10                       # Default 10 (0 = unlimited)
    run-timeout: 120s
    max-total-tokens: 0                    # Default 0 (0 = unlimited)
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # Auto-scan singleton @Tool beans (default true)
    observation:
      enabled: true                        # Auto-register Micrometer Observation interceptor (default true)
  session:
    dir: ./sessions                        # Requires ji-session-jsonl (or ji-agent); omit when providing a custom @Bean SessionStore
    cwd: ./workspace                       # Defaults to ji.workspace.path
    fsync: false                           # fsync every JSONL append (default false)
    max-active-sessions: 500               # Max in-memory sessions before idle eviction (default 0 = unlimited)
    compaction:
      enabled: true                        # Auto-registers Compactor interceptor (default false)
      model: reasoner                      # Summarizer model bean name (defaults to primary model)
      reserve-tokens: 16384
      keep-recent-tokens: 20000
      # context-window: 128000
  skills:
    enabled: true                          # Requires ji-skills (or ji-agent) when locations or workspace skills exist (default true)
    locations:                             # Supports classpath*:, classpath:, file:, and nested Fat-JARs
      - classpath*:skills/
    disclosure: tools                      # tools (default) | prompt-only
    collision-policy: first-wins           # first-wins (default) | last-wins | fail-fast
    slash-commands: false                  # Expands /skill:<name> (default false)
    strict: false                          # Fail startup on any skill diagnostic (default false)
    max-resource-bytes: 256KB              # Minimum 1KB (default 256KB)
    search-threshold: 0                    # >0 switches L1 catalog to BM25 search_skills
  workspace:
    path: ./workspace                      # Requires ji-workspace (or ji-agent) on classpath (fails fast if missing)
    tools: read-only                       # none (default) | read-only | all
    confine: true                          # Default true
    load-resources: true                   # Loads AGENTS.md / CLAUDE.md and .agents/skills (default true)
    bash-env-allowlist: []                 # Env var names exempted from secret scrubbing
    inherit-full-bash-env: false           # Disables bash env scrubbing when true (not recommended)
  mcp:
    prefix-tool-names: true                # Defaults to true when >1 server is configured
    max-output-chars: 20000                # 0 disables truncation
    trust-annotations: false               # Default false (marks remote tools UNTRUSTED)
    servers:                               # Requires ji-mcp on classpath when non-empty
      docs:
        url: https://mcp.example.com/mcp   # Auto-infers HTTP transport
        headers: {}
        timeout: 30s
        protocol: auto                     # auto (default) | session | stateless
      git:
        command: mcp-git                   # Auto-infers STDIO transport
        args: ["--stdio"]
        env: {}
```

---

## 2. Auto-Configured Beans & Programmatic Customizers

| Auto-Configured Bean | Condition / Override Behavior |
|---|---|
| `ChatModel` (one per `ji.models.<name>`) & `ModelRegistry` | Backs off if you declare your own `@Bean ChatModel`; customized via `ModelsBuilderCustomizer` and `@Order`ed `HttpInterceptor` beans |
| Singleton `Agent` | Immutable & thread-safe; collects all `AgentTool<?>`, `@Tool` beans, `AgentInterceptor`, `AgentPlugin`, `AgentEvent.Listener`, and `AgentBuilderCustomizer` beans (use `agent.toBuilder()` for per-request overrides) |
| `SessionManager` | Registered when a unique `Agent` and `SessionStore` exist (`JsonlSessionStore` from `ji.session.dir` or your custom `@Bean SessionStore`); customized via `SessionManagerBuilderCustomizer` |
| `Workspace` / `JsonlSessionStore` / `Skills` | Independent optional auto-configurations (`ji-workspace`, `ji-session-jsonl`, `ji-skills`, or bundled via `ji-agent`); `Workspace` consumes custom `CommandRunner` & `SandboxPolicy` beans |
| `McpPlugin` | Active when `ji.mcp.servers.*` is non-empty (`ji-mcp` required); customized via `McpPluginBuilderCustomizer` |
| Micrometer `AgentInterceptor` | Active at `@Order(Ordered.HIGHEST_PRECEDENCE)` when `ObservationRegistry` is present and `ji.agent.observation.enabled=true` |

> **Fail-Fast Diagnostics**: If you configure `ji.workspace.path`, `ji.session.dir`, `ji.skills.locations`, or `ji.mcp.servers.*` without adding the corresponding optional module (`ji-workspace`, `ji-session-jsonl`, `ji-skills`, `ji-mcp`, or the `ji-agent` umbrella) to `pom.xml`, startup fails immediately via `JiFailureAnalyzer` with the exact Maven `<dependency>` snippet to paste.

---

**← Previous:** [Production Readiness Checklist](../guides/production-checklist.md) · **Next →** [Exceptions (`JiException.Code`) & Events](exceptions-and-events.md)
