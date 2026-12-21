# Spring Boot 4 全量配置项参考 (`ji.*`)

[English](spring-properties.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

本文档列出 `ji-spring-boot-starter`（对应 `JiProperties`）支持的全部 `application.yml` 配置属性。Starter 内置 `META-INF/spring-configuration-metadata.json`（IDEA 自动代码补全）与 `JiFailureAnalyzer`（缺依赖或配置错误时输出可读的修复指引卡片）。

---

## 1. 完整 `application.yml` 配置字典

```yaml
ji:
  models:
    reasoner:
      type: openai                         # openai（默认） | anthropic | gemini
      provider: deepseek                   # 注册到 ModelRegistry 的逻辑厂商标识
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro               # 必填：具体模型 ID
      api-mode: chat-completions           # responses（OpenAI 官方域名默认） | chat-completions（兼容域名默认）
      reasoning: false                     # 是否开启推理思考块回放
      default-max-tokens: 8192
      context-window: 128000
      headers:                             # 每次 HTTP 请求附加的静态头
        x-tenant: acme
      extra-body: {}                       # 合并至请求 JSON 顶层的厂商自定义参数
      ttfb-timeout: 60s                    # 首包响应头超时（默认 60s，0s 关闭）
      idle-timeout: 120s                   # SSE 数据帧间最大静默超时（默认 120s，0s 关闭）
      # total-timeout: 10m                 # 可选：单次 HTTP 请求总超时
      max-sse-frame-bytes: 4MB             # 单帧 SSE 缓冲上限（最小 1KB，默认 4MB）
      http-proxy: ""                       # 可选 HTTP 代理地址
      max-retries: 2                       # 流安全最大重试次数（默认 0）
      primary: true                        # 多模型并存时标记为主模型
  agent:
    model: reasoner                        # 指定主模型 Bean 名或 provider/modelId
    system-prompt: "你是一个严谨的工程助手。"
    # thinking-level: medium               # off | minimal | low | medium | high | xhigh | max
    tool-execution-mode: parallel          # parallel（默认） | sequential
    executor-mode: auto                    # auto（默认） | spring | virtual
    max-turns: 50                          # 默认 50（0 为不限）
    max-handoffs: 10                       # 默认 10（0 为不限）
    run-timeout: 120s                      # 单次 Run 总超时
    max-total-tokens: 0                    # 单次 Run 累计 Token 上限（默认 0 不限）
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # 自动扫描单例 Bean 上的 @Tool 方法（默认 true）
    observation:
      enabled: true                        # 是否自动装配 Micrometer Observation 拦截器（默认 true）
  session:
    dir: ./sessions                        # 本地 JSONL 目录（需引 ji-session-jsonl 或 ji-agent；自定义 @Bean SessionStore 时请删除此项）
    cwd: ./workspace                       # 写入 SessionHeader.cwd，默认跟随 ji.workspace.path
    fsync: false                           # 每次写入后强制磁盘 fsync（默认 false）
    max-active-sessions: 500               # SessionManager 内存最大缓存会话数，超限自动淘汰空闲会话（默认 0 不限）
    compaction:
      enabled: true                        # 自动注册 Compactor 上下文无损压缩拦截器（默认 false）
      model: reasoner                      # 摘要模型 Bean 名（默认复用主模型）
      reserve-tokens: 16384
      keep-recent-tokens: 20000
      # context-window: 128000
  skills:
    enabled: true                          # 需引 ji-skills 或 ji-agent（默认 true）
    locations:                             # 支持 classpath*:、classpath:、file: 及 Spring Boot 嵌套 Fat-JAR
      - classpath*:skills/
    disclosure: tools                      # tools（默认） | prompt-only
    collision-policy: first-wins           # first-wins（默认） | last-wins | fail-fast
    slash-commands: false                  # 是否启用 /skill:<name> 斜杠展开（默认 false）
    strict: false                          # 技能解析存在告警时是否启动期直接失败（默认 false）
    max-resource-bytes: 256KB              # L3 单附属文件读取大小上限（最小 1KB，默认 256KB）
    search-threshold: 0                    # >0 时超过该数量自动切换为 BM25 search_skills 检索
  workspace:
    path: ./workspace                      # 工作区根目录（需类路径存在 ji-workspace 或 ji-agent，否则启动期 fail-fast）
    tools: read-only                       # none（默认） | read-only | all
    confine: true                          # 严格限制文件工具不可越出工作区（默认 true）
    load-resources: true                   # 自动发现 AGENTS.md / CLAUDE.md 与 .agents/skills（默认 true）
    bash-env-allowlist: []                 # 免于 bash 敏感环境变量清洗的白名单
    inherit-full-bash-env: false           # 为 true 时关闭 bash 环境变量脱敏（不推荐）
  mcp:
    prefix-tool-names: true                # 多服务时默认为 true（添加 server__ 前缀防重名）
    max-output-chars: 20000                # 单次返回最大字符截断阈值（0 表示不截断）
    trust-annotations: false               # 默认 false（外部 MCP 工具一律按 UNTRUSTED 处理）
    servers:                               # 非空时需类路径存在 ji-mcp，否则启动期 fail-fast
      docs:
        url: https://mcp.example.com/mcp   # 配 url 自动推断为 HTTP 传输
        headers: {}
        timeout: 30s
        protocol: auto                     # auto（默认） | session | stateless
      git:
        command: mcp-git                   # 配 command 自动推断为 STDIO 传输
        args: ["--stdio"]
        env: {}
```

---

## 2. 自动装配 Bean 与编程式扩展钩子（Customizer）

| 自动注册的 Spring Bean | 装配条件与自定义扩展方式 |
|---|---|
| `ChatModel`（每个 `ji.models.<name>` 一个）与 `ModelRegistry` | 若用户手动声明了 `@Bean ChatModel` 则自动让位；支持注册 `ModelsBuilderCustomizer`（定制 mTLS `HttpClient` 等）及带 `@Order` 的 `HttpInterceptor` Bean |
| 单例 `Agent` | 线程安全且不可变；自动聚合容器中所有 `AgentTool<?>`、`@Tool` 服务、`AgentInterceptor`、`AgentPlugin`、`AgentEvent.Listener` 与 `AgentBuilderCustomizer`（按请求派生请使用 `agent.toBuilder()`） |
| `SessionManager` | 当容器中存在唯一 `Agent` 与 `SessionStore`（来自 `ji.session.dir` 或你自定义的 `@Bean JdbcSessionStore`）时自动装配；支持 `SessionManagerBuilderCustomizer` |
| `Workspace` / `JsonlSessionStore` / `Skills` | 各自独立按需装配（`ji-workspace`、`ji-session-jsonl`、`ji-skills`，或通过全家桶 `ji-agent` 一次引入）；`Workspace` 自动接管用户注册的 `@Bean CommandRunner` 与 `@Bean SandboxPolicy` |
| `McpPlugin` | 配置 `ji.mcp.servers.*` 时触发连接并在容器关闭时自动断开；支持通过 `McpPluginBuilderCustomizer` 编程式定制 |
| Micrometer 观测 `AgentInterceptor` | 类路径存在 `ObservationRegistry` 且 `ji.agent.observation.enabled=true` 时以 `@Order(Ordered.HIGHEST_PRECEDENCE)` 自动装配，零额外依赖输出 `ji.agent.run/model/tool` 观测数据 |

> **启动期 Fail-Fast 精准诊断**：若你在 YAML 中配置了 `ji.workspace.path`、`ji.session.dir`、`ji.skills.locations` 或 `ji.mcp.servers.*`，却忘了在 `pom.xml` 引入对应的可选模块（`ji-workspace`、`ji-session-jsonl`、`ji-skills`、`ji-mcp` 或全家桶 `ji-agent`），应用会在启动瞬间经 `JiFailureAnalyzer` 打印清晰的 `APPLICATION FAILED TO START` 提示及需要粘贴的 Maven 坐标，绝不静默失效。

---

**← 上一篇：** [生产上线检查清单](../guides/production-checklist.zh-CN.md) · **下一篇 →** [错误码 (`JiException.Code`) 与事件字典](exceptions-and-events.zh-CN.md)
