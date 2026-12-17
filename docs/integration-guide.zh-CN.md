# ji-agent 完整接入文档

[English](integration-guide.md) | **简体中文** | [返回 README](../README.zh-CN.md)

> `ji-agent` 的 Agent 执行循环、追加式 JSONL 会话、无损压缩与拦截器体系设计灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)，本文档所有接口、配置项与行为均严格对应当前仓库的实际实现。

---

## 目录

1. [环境要求与模块选型](#1-环境要求与模块选型)
2. [Maven 依赖引入](#2-maven-依赖引入)
3. [模型接入与容错路由 (`ji.ai`)](#3-模型接入与容错路由-jiai)
4. [构建 Agent、工具开发与结构化输出 (`ji.core`)](#4-构建-agent工具开发与结构化输出-jicore)
5. [流式事件、取消信号与预算护栏](#5-流式事件取消信号与预算护栏)
6. [生命周期拦截器与人工审批 (`AgentInterceptor` & `Approval`)](#6-生命周期拦截器与人工审批-agentinterceptor--approval)
7. [多轮会话、追加式持久化与无损压缩 (`AgentSession` & `ji.session`)](#7-多轮会话追加式持久化与无损压缩-agentsession--jisession)
8. [Workspace 工作区、Skills、Code Mode、MCP、ACP 与评估套件 (`ji-agent`、`ji-codemode`、`ji-mcp`、`ji-acp`、`ji-eval`)](#8-workspace-工作区skills-code-modemp-acp-与评估套件-ji-agentji-codemodeji-mcpji-acpji-eval)
9. [Spring Boot 4 自动装配接入 (`ji-spring-boot-starter`)](#9-spring-boot-4-自动装配接入-ji-spring-boot-starter)
10. [错误码体系 (`JiException`) 与架构边界](#10-错误码体系-jiexception-与架构边界)
11. [生产可观测性与多租户安全实践](#11-生产可观测性与多租户安全实践)

---

## 1. 环境要求与模块选型

* **JDK**：Java 21+
* **Spring Boot**（仅使用 Starter 时）：Spring Boot 4.x（当前对齐 `4.2.0`）

| 接入场景 | 需要引入的模块 |
|---|---|
| 纯内存 / 服务端无文件 I/O Agent（内置 `ji.middleware`：`Interceptors`、`Compactor`、`ToolSearch`、`Skills`、`Subagents`、`SignalBus`） | `ji-agent-core` |
| 路径受限工作区文件工具（`read`/`write`/`edit`/`ls`/`find`/`grep`）及显式开启的非 OS 沙箱 `bash`、`AGENTS.md`/`.agents/skills`（`SkillSources`）、JSONL 持久化 | `ji-agent`（传递依赖 `ji-agent-core`） |
| 沙箱化 ES2024 编程式工具编排（`CodeMode`、`CodeSandbox`、`Promise.all` 并发） | `ji-codemode`（依赖 `ji-agent-core` 与 GraalJS Community 25.6+ MIT/UPL-1.0） |
| 需要连接 MCP Server | `ji-mcp`（显式依赖 `ji-agent-core` 与官方 `io.modelcontextprotocol.sdk:mcp`） |
| 将 Agent 通过 ACP v1 接入 JetBrains IDE / Zed | `ji-acp`（仅依赖 `ji-agent-core`，零新增运行时依赖） |
| Agent 测试、VCR 录制回放与 CI 评估门禁 | `ji-eval`（仅依赖 `ji-agent-core`，零 JUnit 或第三方依赖） |
| Spring Boot 4 应用自动装配 | `ji-spring-boot-starter`（`Workspace`/`JsonlSessionStore` 需显式引入 `ji-agent`，声明式 MCP 需显式引入 `ji-mcp`；已配置但缺对应模块时启动期 fail-fast） |

核心包分层（由 ArchUnit 强制校验，零环依赖）：
* `ji.ai`：无状态模型客户端、协议实现、`Chain`、Schema、流式事件、取消令牌与异常。
* `ji.core`：不可变 `Agent`、内置原生粘性 `Handoff` 与对称持久化恢复 `resume()` / `resume(ResumeInput)` 的 `AgentSession`、`RunContext`、`AgentTool`、`AgentInterceptor`、`Approval`、`SessionCheckpoint`。
* `ji.middleware`：严格基于 `ji.ai` + `ji.core` 公开 API 构建的内置中间件（`Interceptors`、`Compactor`、`ToolSearch`、`Skills`、`Subagents`、`SignalBus`），与用户代码完全平权。
* `ji.session`：线性追加式 `SessionManager`、`SessionStore`、`SessionHeader`、`SessionEntry`（6 个核心变体）、`SessionEvent` 与前缀 `fork()`。
* `ji.agent`：工作区插件 `Workspace`、`StandardTools`、`SkillSources`、`CommandRunner`、`SandboxPolicy`、`JsonlSessionStore`。
* `ji.codemode`：独立沙箱编程式工具编排模块（`CodeMode`、`CodeSandbox`）。
* `ji.mcp`：独立 MCP 客户端模块（`McpPlugin`、`McpConnection`）。
* `ji.acp`：零新增依赖的 ACP v1 NDJSON JSON-RPC 2.0 服务端（`AcpServer`、`AcpClient`、`AcpSessionFactory`）。
* `ji.eval`：零新增依赖的测试与评估套件（`MockChatModel`、`Vcr`、`RecordingChatModel`、`RecordingTools`、`Grader`、`Eval`）。
* `ji.spring`：Spring Boot 4 自动配置、`ModelsBuilderCustomizer`、prototype `Agent.Builder`、`AgentBuilderCustomizer`、`SessionManagerBuilderCustomizer`、零额外依赖 Micrometer `Observation` 拦截器与 `@ConfigurationProperties`。

---

## 2. Maven 依赖引入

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
  <!-- 必选：核心引擎（唯一运行时依赖为 tools.jackson.core:jackson-databind 3.x） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- 可选：Workspace 工具集、SkillSources 与 JsonlSessionStore -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- 可选：沙箱化 Code Mode（GraalJS Community + Virtual Threads） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-codemode</artifactId>
  </dependency>

  <!-- 可选：独立 MCP 客户端桥接（自带官方 io.modelcontextprotocol.sdk:mcp） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-mcp</artifactId>
  </dependency>

  <!-- 可选：Agent Client Protocol（ACP v1）IDE stdio 服务端 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-acp</artifactId>
  </dependency>

  <!-- 可选：Agent 测试桩、VCR JSONL 录制回放与 CI 评估套件 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-eval</artifactId>
    <scope>test</scope>
  </dependency>

  <!-- 可选：Spring Boot 4 自动装配 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

---

## 3. 模型接入与容错路由 (`ji.ai`)

### 3.1 官方 OpenAI / Anthropic / Google Gemini 与兼容端点

`Models` 直接基于 JDK 21 `java.net.http.HttpClient` HTTP/2 SSE 实现，不依赖任何第三方 AI SDK。

```java
// 1) OpenAI（官方端点默认走 Responses API；未显式传 apiKey 时自动读取 OPENAI_API_KEY）
ChatModel gpt = Models.openai("gpt-6.2-sol").build();

// 2) OpenAI 旗舰（apiMode 可选：官方端点默认 RESPONSES，兼容端点默认 CHAT_COMPLETIONS）
ChatModel astra = Models.openai("gpt-6.3-astra")
        .apiMode(Models.ApiMode.RESPONSES)
        .build();

// 3) Anthropic Messages API（自动读取 ANTHROPIC_API_KEY；自适应思考 + 顶层自动缓存）
ChatModel claude = Models.anthropic("claude-sonnet-5-5")
        .extraBody("cache_control", Map.of("type", "ephemeral", "ttl", "1h")) // 可选覆盖默认 5m 自动缓存
        .build();

// 4) Google Gemini 原生流式 API（官方端点读取 GEMINI_API_KEY；
//    原生支持 thinkingLevel + thoughtSignature 与标准 JSON Schema）
ChatModel gemini = Models.gemini("gemini-4-neon").build();

// 5) OpenAI 兼容厂商（默认 Chat Completions；若服务端回传 reasoning_content 自动原样回放；
//    厂商扩展参数统一走 extraBody，按请求动态映射走 HttpInterceptor）
ChatModel deepseek = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .timeouts(Timeouts.defaults().withTtfb(Duration.ofSeconds(30)).withIdle(Duration.ofSeconds(60)))
        .build();
```

`Models.Builder` 同时支持 `.apiKeySupplier(Supplier<String>)`（动态密钥）、`.httpProxy("http://host:port")`、`.httpClient(HttpClient)`（调用方托管的 TLS/mTLS、自定义执行器或代理）、`.defaultMaxTokens(...)`、`.contextWindow(...)`、`.extraBody(key, value)`（所有厂商通用的模型级顶层 JSON 扩展参数，优先级低于单次请求 `ChatOptions.Builder.extraBody(...)`）与 `.interceptor(HttpInterceptor)`。自定义 `HttpClient` 与 `httpProxy(...)` 互斥，必须使用 `HttpClient.Redirect.NEVER`，且 `ji-agent` 永不关闭它：

```java
HttpClient mtls = HttpClient.newBuilder()
        .sslContext(mtlsContext)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
ChatModel enterprise = Models.compatible("corp", "https://gateway.example.com/v1", "my-model")
        .httpClient(mtls)
        .build();
```

### 3.2 `HttpInterceptor` 传输层拦截

`HttpInterceptor` 环绕整个 HTTP + SSE 请求生命周期，认证头校验在拦截器链执行之后触发，因此可在拦截器中动态注入自定义认证头或修改请求体：

```java
ChatModel model = Models.compatible("corp-gateway", "https://gateway.example.com/v1", "my-model")
        .interceptor(HttpInterceptor.beforeRequest(call -> call
                .withHeader("Authorization", "Bearer " + fetchDynamicToken())
                .withBody("trace_id", call.request().sessionId())
                .onResponse((status, headers) -> {/* 观测响应状态与响应头 */})
                .onSseEvent((eventType, data) -> {/* 观测原始 SSE 帧 */})))
        .build();
```

### 3.3 流安全重试、降级与动态路由

`ChatModel` 提供流安全组合方法（仅在尚未向调用方发射任何 `AssistantEvent` 增量前重试或降级，避免中途重复输出）：

```java
// 最多重试 2 次（指数退避并封顶尊重服务端 Retry-After 头），并支持多模型有序降级链
ChatModel resilient = primary
        .withRetry(RetryPolicy.of(2))
        .withFallback(backupA, backupB);

// 按请求动态路由到不同物理模型
ChatModel router = ChatModel.dynamic(primary.info(), req ->
        req.prompt().messages().size() > 10 ? strongModel : fastModel);

// 按 provider/modelId 注册并查找模型（用于 SessionManager 恢复会话模型状态）
ModelRegistry registry = ModelRegistry.of(primary, backup, fastModel);
```

---

## 4. 构建 Agent、工具开发与结构化输出 (`ji.core`)

`Agent` 是**不可变、线程安全**的蓝图对象，可在多线程间共享复用。

### 4.1 声明式 `@Tool` 绑定（零样板）

支持基础类型、枚举、`Optional<T>`、`List<T>`、`Map<String, T>`、Java `record`，以及在方法参数中自动注入 `AgentTool.Context`（提供 `ctx.cancellation()`、`ctx.emitProgress(...)` 与 `ctx.callTool(...)`）。支持解析 CGLIB / JDK 动态代理背后的接口或父类注解：

```java
public final class OrderTools {
    @Tool(
            value = "查询订单详情",
            readOnly = true,
            idempotent = true,
            promptGuidelines = {"调用前先确认订单号格式"})
    public String getOrder(
            @Description("订单编号") String orderId,
            Optional<Boolean> includeItems,
            AgentTool.Context ctx) {
        ctx.emitProgress("正在查询订单 " + orderId);
        return "order=" + orderId + ", items=" + includeItems.orElse(false);
    }
}

Agent agent = Agent.builder(model)
        .systemPrompt("你是订单客服助手。")
        .toolsFrom(new OrderTools())
        .build();
```

> **编译参数注意（`-parameters`）**：`@Tool` 通过 Java 反射（`Parameter#getName()`）读取方法参数名，因此包含带参 `@Tool` 方法的类在编译时必须开启 `-parameters`（否则 `AgentTools` 会在绑定时直接抛出 `JiException(INVALID_CONFIG)` 快速失败，避免静默生成 `arg0`/`arg1` Schema）。
> * **Spring Boot 项目**（使用 `spring-boot-starter-parent` 或 `org.springframework.boot` Gradle 插件）已自动开启 `-parameters`。
> * **普通 Maven**：在 `maven-compiler-plugin` 中配置 `<parameters>true</parameters>`。
> * **普通 Gradle**：配置 `tasks.withType(JavaCompile).configureEach { options.compilerArgs.add("-parameters") }`。
> * **手工 `javac`**：编译时传入 `javac -parameters`。
> * 若不希望依赖 `-parameters`，可使用编程式 `AgentTool.of(name, desc, InputRecord.class, ...)` —— Java `record` 的组件名天然保留在字节码中。

### 4.2 编程式 `AgentTool`、可见性与嵌套调用

```java
record CalcInput(@Description("左操作数") int a, @Description("右操作数") int b) {}

AgentTool<CalcInput> addTool = AgentTool.of(
                "add",
                "计算两数之和",
                CalcInput.class,
                (input, ctx) -> ToolResult.text(String.valueOf(input.a() + input.b())))
        .readOnly();
```

* **行为标注（`AgentTool.Annotations`）**：`.readOnly()`、`.destructive()`、`.withMetadata(...)`，配合 `Approval` 策略使用。
* **可信注解**：本地 `.readOnly()` / `.destructive()` / `.withMetadata(...)` 是审批、缓存、守卫豁免与工具调度调度的唯一真相。远程 MCP 工具默认使用 `Annotations.UNTRUSTED`（非只读、destructive、非幂等、open-world），只有完全可信的服务端才通过 `McpPlugin.withTrustAnnotations(true)` 或 `withAnnotationsMapper(...)` 显式放行（见 §8.2）。
* **并发策略（`AgentTool.ToolConcurrency`）**：`AUTO`（默认）下 destructive 工具串行、其余并行；`PARALLEL` 显式覆盖 destructive 默认；`SEQUENTIAL` 强制屏障。声明式工具可用 `@Tool(concurrency = AgentTool.ToolConcurrency.PARALLEL)`。
* **可见性（`AgentTool.Exposure`）**：
  * `DIRECT`（默认）：对模型声明且允许工具内部通过 `ctx.callTool(name, args)` 嵌套调用。
  * `MODEL_ONLY`：仅对模型声明，禁止嵌套调用。
  * `DEFERRED`：默认不对模型声明，仅允许 `ctx.callTool(...)` 调用或通过 `session.setActiveTools(...)` 激活。
  * `HIDDEN`：完全隐藏且不可调用。
* **嵌套工具调用**：工具执行时调用 `ctx.callTool("other_tool", Map.of(...))`（或 `ctx.callTool(name, args, scopedCancel)` 为单次嵌套调用/沙箱超时附加子取消令牌）会经过完整的参数校验、拦截器链与事件分发（最大嵌套深度 16），事件自动携带 `parentToolCallId`。

### 4.3 多 Agent 协作：同步子代理（`agent.asTool`）、平级交接（`Handoff`）与异步后台 `Subagents`

三种协作原语正交互补，按执行拓扑选择：
* **`agent.asTool(...)`**（`ji.core`）：同步单次 RPC，父代理阻塞等待子代理返回。
* **`Handoff.to(...)`**（`ji.core`）：在同一份会话历史上平级移交控制权（如分诊 → 专家）。
* **`Subagents`**（`ji.middleware`）：基于 Java 21 虚拟线程的异步 Fork-Join，支持后台并发派发、轮询、`ALL`/`ANY` 汇合、复用已完成子代理会话继续追问，以及父任务退出时自动取消全部孤儿子代理。

1. **同步子代理委派（`agent.asTool(...)`）**：任意 `Agent` 都可直接封装为另一个 `Agent` 的工具，自动继承父级 `CancellationToken`、`parentToolCallId` 并向上汇总 `Usage`：

```java
Agent researcher = Agent.builder(fastModel)
        .systemPrompt("你负责检索并总结信息。")
        .build();

Agent lead = Agent.builder(strongModel)
        .tool(researcher.asTool("research", "将调研任务委派给独立子代理"))
        .build();
```

2. **平级控制权交接（`Handoff`）**：在同一份共享会话历史上将控制权直接移交给专家 `Agent`（通过 `Supplier<Agent>` 支持 `A <-> B` 循环交接图，支持可选 `inputFilter`、`maxHandoffs` 防乒乓保护以及多轮粘性会话）：

```java
Agent billing = Agent.builder(strongModel).systemPrompt("你是账单专家。").build();
Agent triage = Agent.builder(fastModel)
        .systemPrompt("将账单相关问题转交给账单专家。")
        .tool(Handoff.to("transfer_to_billing", "转接账单专家", billing))
        .maxHandoffs(5)
        .build();

try (AgentSession session = triage.newSession()) {
    session.run("订单 #42 被重复扣款了"); // triage 交接给 billing -> billing 回复
    // 此时 session.agent() 为 billing，后续轮次直接路由给 billing
    session.run("这是我的付款凭证。");
}
```

3. **异步后台子代理（`Subagents` 插件）**：零额外依赖、结构化并发，暴露四个固定工具（`spawn_agent`、`await_agent`、`poll_agents`、`cancel_agent`），支持并发/总派发上限、按 `task_id` 延续子会话、不重复计数的 Token 汇总与孤儿自动清理：

```java
Subagents subagents = Subagents.builder()
        .agent("researcher", "并行代码库调研与架构梳理", researcher)
        .agent("reviewer", "Java 21 并发与安全深度评审", reviewer)
        .maxConcurrent(4)
        .maxTotalSpawns(16)
        .defaultSubagentTimeout(Duration.ofMinutes(2))
        .build();

Agent coordinator = Agent.builder(strongModel)
        .plugin(subagents)
        .build();
```

### 4.4 结构化输出（`Class<T>` 与泛型 `TypeToken<T>`）

支持 `Agent.OutputMode.AUTO`（无工具时优先走原生 JSON Schema，有工具时走合成提交工具）、`NATIVE` 与 `FINAL_TOOL` 三种模式：

```java
@Description("代码评审结论")
record ReviewReport(boolean approved, String summary, Optional<List<String>> issues) {}

AgentResponse.Structured<ReviewReport> res = agent.run("评审这段代码", ReviewReport.class);
ReviewReport report = res.value();

// 复杂泛型（如 List<ReviewReport>）使用 TypeToken
AgentResponse.Structured<List<ReviewReport>> listRes = agent.run(
        "输出问题列表",
        new TypeToken<List<ReviewReport>>() {},
        Agent.OutputMode.AUTO);
```

### 4.5 多模态消息（图片、PDF 与文档）

`Content` 在 OpenAI（Responses / Chat）、Anthropic 与 Gemini 三套协议上统一支持原始字节、Base64、`data:` URI 与远端 URL（`http/https/gs`），并自动通过 PNG/JPEG/GIF/WebP/`%PDF-` 文件头魔数、`data:` 头或常见扩展名推断 `mimeType`，绝大多数场景无需手传：

```java
Message userMsg = Message.user(List.of(
        Content.text("审核这份发票和收据"),
        Content.pdf(pdfBytes, "invoice.pdf"),                 // application/pdf
        Content.pdf("https://cdn.example.com/contract.pdf"),  // URL PDF（自动提取文件名）
        Content.image(pngBytes),                              // 魔数自动识别 image/png
        Content.image("https://cdn.example.com/receipt.png"), // URL 图片
        Content.document(csvBytes, "ledger.csv")));           // 扩展名自动识别 text/csv
AgentResponse resp = agent.run(List.of(userMsg));
```

遇到生僻格式无法自动推断时，使用显式重载兜底（如 `Content.image(bytes, "image/avif")`、`Content.document(bytes, "application/custom", "file.bin")`）。

---

## 5. 流式事件、取消信号与预算护栏

### 5.1 流式回调与异步执行

```java
CancellationToken cancel = new CancellationToken();
RunContext.Key<String> TENANT_ID = RunContext.Key.of("tenantId"); // 自动透传至并发工具与子 Agent
RunContext.Key<String> LOCAL_TAG = RunContext.Key.local("local"); // 仅限单次 Run 隔离

AgentResponse response = agent.stream("分析当前架构")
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

// 异步执行（基于虚拟线程，cancel(true) 会联动取消底层 CancellationToken）
CompletableFuture<AgentResponse> future = agent.stream("后台任务").completeAsync();
```

> **可信单次调用上下文（`RunContext`）**：切勿将租户 ID、用户 ID 或鉴权主体作为 LLM 工具参数传入，也不要在并行虚拟线程工具中依赖 `ThreadLocal`。通过 `AgentStream.context(key, value)` 注入可信业务属性后，会自动透传至 `@Tool`（可直接声明 `RunContext` 或 `AgentTool.Context` 参数）、`Agent.asTool(...)` 与异步 `Subagents`；中间件内部状态请使用 `RunContext.Key.local(...)` 严格隔离。

> **执行器、诊断出口与取消订阅**：`Agent.Builder.executor(Executor)`（默认虚拟线程执行器）同时接管 `completeAsync()` 与并行工具执行——在 Spring 中注入可传播上下文的 TaskExecutor，即可跨异步边界保留 MDC、`SecurityContext` 与 Micrometer Observation 上下文。Spring Boot 4 的 `ji.agent.executor-mode` 默认 `auto`，仅当 `spring.threads.virtual.enabled=true` 时使用 Boot 的 `applicationTaskExecutor`；未开虚拟线程但依赖 `TaskDecorator` 传播上下文的应用应显式设 `executor-mode: spring`（AUTO 刻意不回退到任意有界 Executor）。`Agent.Builder.onError(Consumer<Throwable>)` 承接被故障隔离的事件监听器/观察者异常（默认 no-op），使零日志依赖的生产环境仍可诊断。`CancellationToken.onCancel(...)` 返回 `CancellationToken.Subscription`，以 try-with-resources 关闭即可解绑监听。

### 5.2 运行护栏、`ToolSearch` 与内核指标

```java
Agent agent = Agent.builder(model)
        .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL) // 默认值；destructive 工具仍形成串行屏障
        .plugin(ToolSearch.of(manyMcpTools))                 // 将海量工具标为 DEFERRED，仅暴露固定 search_tools/invoke_tool（保 KV-Cache）
        .maxTurns(20)                                        // 0 表示不限制
        .runTimeout(Duration.ofSeconds(60))                  // 单次运行总超时
        .maxTotalTokens(100_000)                             // 单次运行累计 Token 上限，超限抛 BUDGET_EXCEEDED
        .onEvent(event -> {
            // 全局容错事件监听器（覆盖 AgentStart/TurnStart/MessageStart/MessageUpdate（仅增量）/
            // MessageEnd/ToolExecutionStart/ToolExecutionProgress/ToolExecutionEnd/TurnEnd/AgentEnd/AgentFailed）
        })
        .build();

AgentResponse res = agent.run("排查故障原因");
AgentResponse.Metrics m = res.metrics(); // firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors
double cacheHitRate = res.cacheHitRate();

// 从共享单例 Agent 无副作用派生变体
Agent fastVariant = agent.toBuilder().model(fastModel).removeTool("bash").maxTurns(5).build();
```

> **内核级性能与准确率保障**：
> * `JsonCodec` 默认强制按字典序规范化序列化所有 Map 键，彻底避免三家协议、`loopGuard` 与 VCR 指纹的隐式缓存击穿；OpenAI Responses 将系统提示词前置为 `developer` 消息吃满前缀缓存；`AnthropicProtocol` 默认启用顶层自动 `cache_control`（可通过 `extraBody` 覆盖为 `ttl: "1h"` 等任意扩展参数）。
> * `ToolExecutionMode.PARALLEL` 下，非 destructive 工具通过配置的执行器（默认虚拟线程）并发执行；destructive 或显式 `.sequential()` 工具形成写后读（RAW）屏障。确认安全时可用 `ToolConcurrency.PARALLEL` 显式覆盖 destructive 默认。混合批次采用分段屏障调度，不再整批退化为串行。
> * `ToolSearch` 内置零依赖驼峰/蛇形分词 + CJK 二元 Bigram 与 BM25 IDF 打分，并支持通过 `ToolSearch.Builder.retriever(...)` 插拔自定义检索器。
> * `Schema.validateToolArguments` 校验前自动执行无损标量强转（`"42"` → `42L`、`"3.5"` → `3.5`、`"true"` → `true`），未知工具调用按编辑距离自动提示最接近工具名（`Did you mean: "..."?`）。
> * `grep` 与 `Schema` 的 pattern 校验统一经 `BoundedRegex` 执行：pattern 长度上限 2,048 字符、逐行 250ms deadline，灾难性回溯会快速失败（工具错误/校验超时）而非钉住线程；任何来自不可信输入的正则都应做同样处理。
> * 默认 `thinkingLevel` 为 `null`（遵循模型自身默认行为）；显式调用 `.thinkingLevel(ThinkingLevel.LOW / MEDIUM / HIGH / MAX / OFF)` 才会覆盖下发。

---

## 6. 生命周期拦截器与人工审批 (`AgentInterceptor` & `Approval`)

### 6.1 四阶段栈式拦截器（`AgentInterceptor` 与 `Interceptors`）

执行流按 `interceptRun → interceptTurn → interceptModel → interceptTool` 严格栈式嵌套，`AgentInterceptor` 保持纯粹的四阶段 SPI 与函数式适配器，所有开箱即用的生产运行时中间件统一收口在 `Interceptors` 中；`aroundRun`/`aroundTurn`/`aroundModel`/`aroundTool` 工厂与默认钩子即完整拦截器契约。

```java
// 1) 动静上下文物理隔离：仅在当次模型调用尾部挂载易变状态，不改 systemPrompt（保 KV-Cache）且不写入历史
AgentInterceptor dynamicCtx = Interceptors.dynamicContext(call ->
        "当前 UTC 时间：" + Instant.now() + " | 第 " + call.turn() + " 轮");

// 2) 并行输入护栏与写前屏障（正常请求零延迟，触发即刻取消在途流并抛 JiException.Code.GUARDRAIL）
AgentInterceptor inputGuard = Interceptors.parallelGuard(call ->
        call.inputMessages().toString().contains("DROP TABLE") ? "拦截高危 SQL 请求" : null);

// 3) 可逆产物卸载 / 只读工具按会话隔离 TTL 缓存 / 时序前置策略守卫（FSM）/ 死循环熔断
AgentInterceptor guardrails = Interceptors.offloadToolOutput(32_000, (call, fullText) -> artifactStore.put(fullText))
        // 使用 ji-agent Workspace 时可直接用 workspace.offloadToolOutput(32_000) 落盘到 .ji/artifacts/
        // 也可使用 Interceptors.truncateToolOutput(32_000) 做纯内存头尾截断
        .andThen(Interceptors.cacheReadOnlyTools(Duration.ofSeconds(30), 128))
        .andThen(Interceptors.requireBefore("refund", "lookup_order")) // 或 Interceptors.toolPolicy(...)
        .andThen(Interceptors.loopGuard(3))
        .andThen(AgentInterceptor.guardTool(call ->
                "bash".equals(call.toolCall().name()) && String.valueOf(call.arguments().get("command")).contains("rm -rf")
                        ? ToolResult.error("禁止执行危险删除命令")
                        : null));

// 4) 预算软着陆、完成前确定性验证闭环（Gather->Act->Verify）、工具并发度限流与连续报错升级强模型
AgentInterceptor budgetAndRouting = Interceptors.softLanding(15, Duration.ofSeconds(45))
        .andThen(Interceptors.verifyBeforeFinish(2, outcome -> checkTestsPass(outcome)))
        .andThen(Interceptors.limitToolConcurrency(8))
        .andThen(Interceptors.escalateModel(strongModel, 2));

Agent agent = Agent.builder(fastModel)
        .interceptor(dynamicCtx.andThen(inputGuard).andThen(guardrails).andThen(budgetAndRouting))
        .build();
```

### 6.2 人机协同审批（`Approval` + `SignalBus`）

`Approval` 本身就是一个 `AgentInterceptor`，既可全局注册到 `Agent.Builder`，也可通过 `.interceptor(approval)` 挂载到单次请求：

```java
SignalBus bus = new SignalBus();

Approval approval = Approval.builder(
                bus.approvalHandler(
                        req -> {
                            // 将审批请求推送给前端/IM/回调队列
                            // req.requestId(), req.toolName(), req.arguments(), req.annotations()
                        },
                        Duration.ofMinutes(5)))
        .forDestructive() // 也可使用 .skipReadOnly() / .forTools("bash", "write") / .when(predicate)，不加条件默认拦截全部工具
        .build();

// 外部收到用户确认后投递决定（线程安全，支持先投递后等待与先等待后投递）：
bus.decideApproval(requestId, Approval.Decision.approved());
// 或修改参数后放行：Approval.Decision.approvedWithArguments(modifiedArgs)
// 或拒绝并让模型继续：Approval.Decision.denied("参数不合规")
// 或拒绝并立即终止本轮 Run：Approval.Decision.deniedAndTerminate("高危操作已中止")
```

### 6.3 持久化挂起/恢复（`SessionCheckpoint`）

长时间审批或外部客户端工具不要阻塞虚拟线程：`Approval.durable()` / `Interceptors.suspendOn(...)` 在缺解决策时返回 `ToolResult.suspended(...)`，该 toolCall 保持未配对，本轮以 `AgentResponse.isSuspended()` 结束：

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
        // pending.phase() == SUSPENDED；pending.toolCalls() 给出待决策的 toolCallId/参数
        sessions.evictIfIdle("deploy-1"); // 释放 Pod，checkpoint 已持久化

        // 之后在任意共享同一 SessionStore 的 Pod 上：
        AgentSession resumed = sessions.open("deploy-1");
        resumed.resume(new ResumeInput(
                        List.of(), // 外部已完成的 ToolResult（可选）
                        Map.of(pending.toolCalls().get(0).toolCallId(),
                                Approval.Decision.approved())))
                .complete();
    }
}
```

恢复契约：

* `run()/stream()` 在会话处于 `SUSPENDED` 或 `INTERRUPTED`（如未配对 toolCall、未结算终止、未完成 handoff）时 fail-fast 抛 `JiException(SESSION)`。
* `resume(ResumeInput)` 用于恢复 `SUSPENDED` 会话，通过 `SessionStore.appendIfLeaf(...)` 原子追加 `CLAIMED` 与外部 `ToolResult`。
* 无参 `resume()` 同时负责 `IDLE` 态普通续跑与 `INTERRUPTED` 态崩溃恢复（未配对 toolCall 按 at-least-once 重跑，或收尾未完成 handoff/termination）；在 `SUSPENDED` 态调用无参 `resume()` 会 fail-fast，确保不绕过外部审批决策。
* 外部工具可直接返回 `ToolResult.suspended(...)`，客户端结果通过 `ResumeInput.toolResults()` 回填，不重复执行。
* `AgentResponse.isSuspended()` + `pendingExecution()` 是唯一状态面；`pendingExecution()` 只报告 `SUSPENDED`/`INTERRUPTED` 状态，不伪造底层 provider `StopReason`。

---

## 7. 多轮会话、追加式持久化与无损压缩 (`AgentSession` & `ji.session`)

### 7.1 有状态会话与实时转向

```java
try (AgentSession session = agent.newSession("chat-1")) {
    session.run("先帮我梳理模块列表。");

    // 另一线程可在运行中实时注入转向指令或排队追问：
    session.steer("先聚焦核心包，忽略示例目录。");   // 当前工具批结束后立即打断并转向
    session.followUp("总结完后再列一个风险清单。"); // 主循环即将结束时作为下一轮输入继续

    // 运行期动态切换会话状态（自动持久化到 SessionLog）
    session.setModel(strongModel);
    session.setThinkingLevel(ThinkingLevel.HIGH);
    session.setSystemPrompt("新的系统提示词");
    session.setActiveTools(List.of("read", "grep"));

    // 取消当前执行 / 等待空闲
    session.abort();
    session.waitForIdle();
}
```

### 7.2 线性追加式持久化与前缀分叉（`SessionManager` + `JsonlSessionStore`）

所有会话事件仅以线性追加方式写入 JSONL 文件（`SessionEntry` 精简为 6 个核心变体：`Message`、`Compaction`、`State`、`Checkpoint`、`UsageRecord` 与前向兼容的 `Unknown`）。`JsonlSessionStore` 会在进程异常退出残留尾部半行时自动截断自愈，并对 `SessionHeader`（`title`、`parentSessionId`、`parentEntryId`、`metadata`）提供原子更新：

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));

try (SessionManager sessions = SessionManager.builder(agent, store)
                .cwd(Path.of(".").toAbsolutePath().toString())
                .modelRegistry(ModelRegistry.of(primaryModel, fastModel))
                .onEvent(ev -> {
                    // 监听 Started / StateChanged / Compacted / CompactFailed /
                    // Forked / Renamed / Reset / Evicted / Closed
                })
                .onError(err -> log.warn("session listener failed", err)) // 显式 handler 会替代 agent.errorHandler()
                .build();
        AgentSession session = sessions.open("session-1")) {

    session.run("方案 A：实现认证模块。");
    String checkpoint = sessions.leafId("session-1");
    session.run("沿着方案 A 继续细化。");

    // 1) 从任意前缀条目分叉为独立新会话（替代原地树跳转）
    try (AgentSession forked = sessions.fork(session, checkpoint, "session-1-fork")) {
        forked.run("在分叉会话中探索方案 B。");
    }

    // 2) 重命名（原子更新 Header）、辅助用量记账与历史读取
    sessions.rename(session, "认证模块设计讨论");
    sessions.appendUsage("session-1", "classifier", "openai", "gpt-5.4-mini", new Usage(120, 20, 0, 0, 0, 140));
    Usage total = sessions.totalUsage("session-1"); // 自动汇总主对话、压缩与 appendUsage 用量
    List<SessionEntry> entries = sessions.entries("session-1");
}
```

Session 监听器异常默认路由到 `Agent.errorHandler()`；显式调用 `SessionManager.Builder.onError(...)` 会替代该 fallback，并按注册顺序组合多个显式 handler。

具备条件追加能力的 Store 与宿主驱动的淘汰：

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));
SessionManager sessions = SessionManager.builder(agent, store)
        .maxActiveSessions(500)   // open/fork 时机会式淘汰最旧空闲会话
        .build();

sessions.evictIdleOlderThan(Duration.ofMinutes(30)); // 宿主定时调用，内核不启动后台线程
```

* `SessionStore.appendIfLeaf(sessionId, expectedLeafId, entries)` / `supportsConditionalAppend()` 提供 O(1) 尾部条件追加：`expectedLeafId` 必须等于当前尾部条目 ID（`null` 仅适用于空会话）。`JsonlSessionStore` 通过单 JVM 分段锁 + `FileChannel.lock()` 保证单写主机互斥，不提供跨主机分布式 fence。
* 空闲淘汰发 `SessionEvent.Evicted`（不是 `Closed`）；`SessionManager.Builder.onError(...)` 仍负责监听器异常隔离。

### 7.3 自动与手动无损上下文压缩（`Compactor`）

`Compactor` 实现了 `AgentInterceptor`，内置中文/CJK 精准 Token 估算、摘要输入标注 `TOOL_ERROR` 以保留失败现场、摘要调用默认关闭长思考（`ThinkingLevel.OFF`，可通过 `withSummarizerOptions` 覆盖），并具备双重触发机制：
1. **阈值预防压缩**：当估算 Token（含系统提示词、工具声明和历史消息）达到 `contextWindow - reserveTokens` 时自动压缩旧消息。
2. **上下文溢出恢复**：当模型返回上下文超长错误时，自动执行强制推进压缩（含超大 `ToolResult` 尾部）并无感重试当轮请求。

```java
// 自动压缩：作为拦截器挂载到 Agent
Compactor compactor = Compactor.of(fastModel, 16_384, 20_000)
        .withContextWindow(128_000); // 可选覆盖模型声明的 contextWindow

Agent agent = Agent.builder(primaryModel)
        .interceptor(compactor)
        .build();

// 手动压缩：生成 Compaction 后写入 SessionManager
compactor.summarize(session.messages(), "保留所有文件路径与结论")
        .ifPresent(c -> sessions.compact(session, c));
```

---

## 8. Workspace 工作区、Skills、Code Mode、MCP、ACP 与评估套件 (`ji-agent`、`ji-codemode`、`ji-mcp`、`ji-acp`、`ji-eval`)

### 8.1 `Workspace` 插件

`Workspace` 实现了 `AgentPlugin`，一次性将路径受限工作区文件工具（默认 `READ_ONLY`）、资源发现与会话存储组合到 `Agent`：

```java
Workspace ws = Workspace.of(Path.of("./repo")) // 默认 READ_ONLY；如需 write/edit/bash 请显式调用 .allTools()
        .withConfine(true)                     // 默认 true：仅对文件工具生效，禁止路径穿越与链式/悬空符号链接越狱
        .withLoadResources(true)               // 自动加载根目录 AGENTS.md / CLAUDE.md 及 .agents/skills 下的 SKILL.md
        .withSessionsDirectory(Path.of("./sessions"));

Agent agent = Agent.builder(model)
        .plugin(ws)
        .build();

// 直接基于同一个 Workspace 共享的 JsonlSessionStore 创建 SessionManager
try (SessionManager sessions = ws.sessions(agent).build()) {
    // 派生隔离的子工作区（如多租户目录），自动校验非法路径名
    Workspace tenantWs = ws.resolve("tenant-a");
}
```

不可信或多租户场景请替换默认 host runner（不是 OS 沙箱），接入真实隔离后端：

```java
Workspace ws = Workspace.allTools(Path.of("./repo"))
        .withCommandRunner(new MyContainerRunner())     // 实现 CommandRunner
        .withSandboxPolicy(SandboxPolicy.host()
                .withNetwork(SandboxPolicy.NetworkAccess.DENY)
                .withWritableRoots(List.of(Path.of("./repo"))));
```

`CommandRunner.capabilities()` 必须如实声明 filesystem/network/environment/resource 能力；`SandboxPolicy.validate(...)` 在要求的维度无法强制执行时，会在 `bash` 运行前 fail-closed。`Workspace.resolve(...)` 会同时继承 runner 与 policy。完整威胁模型见 `docs/security-model.md`。

`StandardTools` 工具清单：
* **只读工具（`READ_ONLY`，默认）**：路径受限的 `read`（支持文本行范围切片与图片 Base64 多模态读取）、`ls`、`find`（glob 过滤并自动遵循层级 `.gitignore`/`.ignore`）、`grep`（正则搜索，自动遵循层级 `.gitignore`/`.ignore`，支持 `glob` 过滤、`contextLines` 上下文行与上限保护）。
* **读写与命令工具（`ALL`，需通过 `Workspace.allTools(path)` 或 `.allTools()` 显式开启）**：额外包含路径受限的 `write`、`edit`（精确匹配 + 唯一行级空白容错回退、保留 CRLF 并回显 Unified Diff），以及由配置的 `CommandRunner` 驱动的 `bash`（默认 `/bin/sh -c`，支持流式进度回传、超时终止与取消强杀；默认从子进程环境中剥离敏感变量——`OPENAI_*`/`ANTHROPIC_*`/`GEMINI_*`/`GOOGLE_API_*`/`AWS_*`/`AZURE_*`/`GCP_*` 前缀及名称含 `API_KEY`/`TOKEN`/`SECRET`/`PASSWORD`/`PASSWD`/`PRIVATE_KEY`/`CREDENTIAL` 的变量，仅通过给 `Workspace` 配置 `SandboxPolicy.withEnvironment(inherit, allowlist)` 放行或恢复全量继承；**默认 host runner 不是 OS 级沙箱**，不可信场景请配合 `Approval` 或隔离的 `CommandRunner` + `SandboxPolicy` 使用）。

### 8.2 MCP 协议桥接（`ji-mcp` / `McpPlugin`）

直接引入独立模块 `io.github.bubbletea007:ji-mcp`（显式传递官方 `io.modelcontextprotocol.sdk:mcp`）。支持 Stdio 与 Streamable HTTP 两种传输方式，支持传统有状态协议与无状态 `2026-07-28` 协议（`Protocol.AUTO` 精准协商回退，或 `.stateless()` 直连 `server/discover`），自动处理带上限与环检测的 `listTools` 分页、透传 MCP `ToolAnnotations` 到 `AgentTool.Annotations`、对含非法入参名（如 `$vectorSearch`）的工具自动降级为 `Exposure.DEFERRED`、重复工具名 fail-fast，并对超长输出执行总量截断保护（默认 20,000 字符）：

```java
try (McpPlugin mcp = McpPlugin.builder()
        .server(McpConnection.ServerConfig.Stdio.of("fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."))
        .server(McpConnection.ServerConfig.Http.withBearerToken("remote", "https://mcp.example.com/mcp", () -> token)
                .stateless()) // 可选：直连无状态 MCP 2026-07-28（默认 AUTO 自动协商）
        .prefixToolNames(true)
        .maxOutputChars(20_000)
        .connect()) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .build();
    System.out.println(agent.run("列出远程 MCP 提供的工具并执行检查").text());
}
```

MCP 服务端上报的 `ToolAnnotations` 属于不可信提示：默认所有发现的 MCP 工具都获得 `AgentTool.Annotations.UNTRUSTED`（`readOnly=false`、`destructive=true`、`idempotent=false`、`openWorld=true`），远程声明无法绕过审批、结果缓存、守卫豁免或串行调度。仅对完全可信的服务端才通过 `McpPlugin.withTrustAnnotations(true)`（Spring 属性 `ji.mcp.trust-annotations: true`）透传上报注解，或用 `McpPlugin.withAnnotationsMapper(...)` 做逐工具控制。

### 8.3 Agent Client Protocol（ACP v1）服务端 (`ji-acp`)

引入可选模块 `io.github.bubbletea007:ji-acp`（除 `ji-agent-core` 外零新增运行时依赖），即可将任意 `Agent`、`SessionManager` 或自定义 `AcpSessionFactory` 通过 NDJSON JSON-RPC 2.0 stdio 接入 JetBrains IDE、Zed 等支持 ACP 的客户端：

```java
AcpServer.builder(sessionManager)
        .name("ji-agent")
        .modelRegistry(registry)
        .approval(handler -> Approval.builder(handler).forDestructive().build())
        .serveStdio();
```

已支持的 ACP v1 方法与内核映射：
* `initialize`：协商 `protocolVersion: 1`，声明 `promptCapabilities`（`image`、`embeddedContext`）、`loadSession` 与 `sessionCapabilities`（`close`，绑定 `SessionManager` 时自动开启 `list` 与 `delete`）。
* `session/new`、`session/load`（返回前通过 `session/update` 完整回放历史消息）、`session/list`、`session/close`、`session/delete`。
* `session/prompt` 与 `session/cancel`：支持 `text`/`image`/`resource`/`resource_link` 输入块，实时流式推送 `agent_thought_chunk`、`agent_message_chunk`、`tool_call`、`tool_call_update`（对 `edit`/`write` 类工具自动附带原生 `diff` 块）、`plan`（通过 `AcpClient.updatePlan(...)` 推送）与 `usage_update`，并支持运行中随时取消。
* 原生 `/` 斜杠命令（`available_commands_update`）：内置 `/clear`（重置会话历史），并支持通过 `AcpServer.Builder.command(name, desc, inputHint, handler)` 注册自定义斜杠命令。
* `session/set_config_option`：动态切换 `model`（基于 `ModelRegistry`）与 `thought_level`（基于 `ThinkingLevel`），状态变更时自动回推 `config_option_update`。
* `session/request_permission`：通过 `AcpClient.approvalHandler()`（或 `AcpServer.Builder.approval(...)`）直接桥接至 `Approval`，内置会话级 `allow_always` / `reject_always` 记忆缓存。
* `fs/read_text_file` 与 `fs/write_text_file`：当客户端声明 `fs` 能力时，可通过 `AcpClient` 直接读写 IDE 未保存缓冲区。

完整可运行示例及 IDE `acp.json` 配置片段见 [`AcpStdioExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java)。

### 8.4 测试桩、VCR 录制回放与 CI 评估套件 (`ji-eval`)

引入可选模块 `io.github.bubbletea007:ji-eval`（除 `ji-agent-core` 外零新增运行时依赖，不绑定任何测试框架），即可在单元测试与 CI 中运行确定性回放与多维度评估门禁：

* **`MockChatModel`**：线程安全的可编排 `ChatModel`（`enqueueText`、`enqueueThinking`、`enqueueToolCall`、`enqueueStructured`、`enqueueError`、`onRequest`），自动记录全部请求（`requests()`、`callCount()`、`lastRequest()`）。
* **`RecordingChatModel`**：VCR 风格 JSONL 磁带录制/回放包装器（`record`、`replay`、`auto`），冻结模型响应，支持按请求 SHA-256 指纹匹配（`Vcr.MatchMode.BY_REQUEST`，天然支持并发）与顺序回放（`Vcr.MatchMode.SEQUENTIAL`）。
* **`RecordingTools`**：与 `RecordingChatModel` 镜像对称的工具级 VCR 拦截器（`record`、`replay`、`auto`、`.onlyTools(...)`、`.excludeTools(...)`），冻结外部工具 I/O，用同一份生产快照离线回归新 Prompt、新模型或新压缩策略。
* **`Grader`**：可组合 `@FunctionalInterface`，内置输出检查（`contains`、`matches`、`exactMatch`）、工具轨迹检查（`calledTool`、`notCalledTool`、`calledToolsInOrder`、`toolArgumentsMatch`、`noToolErrors`）、预算检查（`withinTurns`、`withinTokens`、`withinDuration`）以及结构化大模型裁判（`llmJudge(judgeModel, rubric, passThreshold)`）。
* **`Eval`**：基于虚拟线程的并发数据集执行器（支持 `.target(AgentRunner)` 或自定义 `.task(Function<Eval.Case, AgentResponse>)`），原生支持单轮、多轮（`history`）及多模态（`Message.User input`）用例，生成带可读 `summary()`（含 `cacheHit%`）与 `assertPassRate(double)` / `assertAllPassed()` 门禁断言的 `Eval.Report`。
* **`SessionReplay`**：直接消费线上导出的 JSONL 会话日志（`fromJsonl`、`fromPath`、`fromEntries`），自动还原 `Compaction` 视图并按任意用户轮次或条目 ID 切片（`sliceLastTurn`、`sliceAtTurn`、`sliceAtEntry`），提供线程安全、零副作用的历史工具回放拦截器（`toolInterceptor()` 严格 fail-closed、`toolInterceptorWithFallback()` 未命中时走实时兜底）。

```java
// 将线上翻车的 JSONL 会话 5 行变成确定性 CI 回归用例
SessionReplay replay = SessionReplay.fromPath(Path.of("fixtures/bad-case-42.jsonl"));
SessionReplay.Slice slice = replay.sliceLastTurn();

Agent candidate = productionAgent.toBuilder()
        .systemPrompt(improvedPrompt)
        .interceptor(slice.toolInterceptor()) // 复用历史工具输出，零线上副作用
        .build();

Eval.Report report = Eval.suite("support-eval")
        .target(candidate)
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "回答准确且礼貌"))
        .addCase(slice.toCase("prod-bug-42", Grader.calledTool("lookup_order"), Grader.notContains("幻觉")))
        .addCase("faq", "退货周期几天？", Grader.contains("7 天"))
        .concurrency(4)
        .run()
        .assertPassRate(0.95);
```

### 8.5 Agent Skills 渐进式披露（`Skills` 与 `SkillSources`）

`Skills`（`ji.middleware`）严格基于 `ji.core` 公开 API 实现 `agentskills.io`（`SKILL.md`）三层渐进式披露（KV-Cache 稳定：L2 正文经工具结果按需加载，不篡改系统提示词前缀）：
* **L1（目录）**：在静态系统提示词中注入紧凑 `<available_skills>` XML 元数据；当可见技能数超过 `searchThreshold` 时自动切换为零依赖 BM25 `search_skills`。
* **L2（激活）**：只读 `activate_skill` 按需加载完整 Markdown 指令；可选开启 `/skill:<name>` 斜杠命令展开。
* **L3（附属资源）**：仅当存在附属文件时才暴露只读 `read_skill_resource`，严格限制在单个技能真实根目录内（拒绝路径穿越、符号链接逃逸与二进制文件）。

```java
Skills skills = Skills.builder()
        .source(SkillSources.workspace(Path.of(".")))          // 扫描 .agents/skills（严格路径受限）
        .source(SkillSources.classpath("bundled-skills"))      // 支持目录与 JAR 包内资源
        .enableSlashCommands()                                 // 启用 /skill:<name> 展开
        .searchThreshold(25)                                   // 超过 25 个技能自动切 BM25 search_skills
        .build();

Agent agent = Agent.builder(model)
        .plugin(skills)
        .build();
```

`Workspace.of(root)` 在 `loadResources` 与 `loadSkills` 开启时会自动扫描 `.agents/skills`；用户全局 `~/.agents/skills` 需通过 `SkillSources.userHome()` 显式引入。

### 8.6 沙箱化编程式工具编排（`ji-codemode`）

引入可选模块 `io.github.bubbletea007:ji-codemode`（底层 GraalJS Community 25.6+ MIT/UPL-1.0，完全隐藏在包私有 `GraalJsRuntime` 后），让模型在受限 ES2024 沙箱内用脚本完成循环、过滤与 `Promise.all` 并发编排，中间结果不进入 LLM 上下文：

```java
try (CodeSandbox sandbox = CodeSandbox.builder()
        .timeout(Duration.ofSeconds(30))
        .maxStatements(1_000_000)
        .maxToolCalls(64)
        .maxConcurrentToolCalls(8)
        .build()) {

    CodeMode codeMode = CodeMode.builder()
            .tools(StandardTools.readOnly(Path.of("."), true))
            .sandbox(sandbox) // 复用同一 Engine；调用方负责关闭 sandbox
            .build();

    Agent agent = Agent.builder(model)
            .plugin(Workspace.of(Path.of(".")).withTools(Workspace.ToolsMode.NONE)) // 挂载 AGENTS.md，避免重复暴露直调文件工具
            .plugin(codeMode)
            .build();
}
```

被托管工具自动降级为 `Exposure.DEFERRED`，脚本内所有调用均通过 `AgentTool.Context.callTool(name, args, cancel)` 走完拦截器链、`Approval`、全链路超时取消与用量统计。完整示例见 [`FullStackCodingAgentExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java) 与 [`CodeModeEvalBenchmarkExample.java`](../examples/src/main/java/io/github/bubbletea007/ji/examples/CodeModeEvalBenchmarkExample.java)。

---

## 9. Spring Boot 4 自动装配接入 (`ji-spring-boot-starter`)

引入 `ji-spring-boot-starter` 后，Spring Boot 4 自动加载四个有序自动配置——`JiModelsAutoConfiguration`、`JiWorkspaceAutoConfiguration`、`JiMcpAutoConfiguration`、`JiAutoConfiguration`——并内置 `META-INF/spring-configuration-metadata.json` 提供 IDE 配置补全。缺失可选依赖时由 `JiFailureAnalyzer` 输出 Spring Boot 标准的 `APPLICATION FAILED TO START` 诊断卡片。

### 9.1 完整 `application.yml` 配置参考

```yaml
ji:
  models:
    reasoner:
      type: openai                         # openai（默认） | anthropic | gemini
      provider: deepseek                   # 逻辑 provider 名（用于 ModelRegistry 键）
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro               # 必填
      api-mode: chat-completions           # 可选：responses（OpenAI 官方端点默认） | chat-completions（兼容端点默认）
      headers:                             # 可选：附加到每次请求的静态 HTTP 请求头
        x-tenant: acme
      extra-body:
        thinking:
          type: enabled
      reasoning: true
      default-max-tokens: 8192
      context-window: 1000000
      ttfb-timeout: 60s                  # 可选；响应头超时（默认 60s）
      idle-timeout: 120s                 # 可选；SSE 块间空闲超时（默认 2m）
      # total-timeout: 10m               # 可选；端到端总预算（不设则不限）
      max-sse-frame-bytes: 4MB             # 可选；DataSize SSE 帧/行上限（默认 4 MiB，最小 1 KiB）
      http-proxy: ""                       # 可选 HTTP 代理，如 http://127.0.0.1:7890
      max-retries: 2                       # 最大重试次数（0 表示不重试）
      primary: true                        # 多模型时标记主模型
    claude:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
      model: claude-sonnet-5-5
      extra-body:                          # 可选：模型级顶层 JSON 扩展字段（适用于所有厂商）
        cache_control:
          type: ephemeral
          ttl: 1h
  agent:
    model: reasoner                        # 指定主模型 Bean 名或 provider/modelId（多模型且无 primary 时必填）
    system-prompt: "你是一个严谨的工程助手。"
    # thinking-level: medium               # 可选：off | minimal | low | medium | high | xhigh | max（不配则保持模型默认）
    tool-execution-mode: parallel          # parallel（默认） | sequential
    executor-mode: auto                    # auto | spring | virtual；auto 仅在 spring.threads.virtual.enabled=true 时接管 Boot 的 applicationTaskExecutor，否则用 core 虚拟线程
    max-turns: 50                          # 默认 50（0 表示不限）
    max-handoffs: 10                       # 默认 10（0 表示不限）
    run-timeout: 120s
    max-total-tokens: 0                    # 默认 0（0 表示不限）
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # 默认 true：自动扫描声明了 @Tool 的非 @Lazy 单例 Bean
  skills:
    enabled: true                          # 默认 true；存在 locations / Skill.Source / Skill Bean 时自动装配
    locations:                             # 支持 classpath*:、classpath:、file: 及 Spring Boot 嵌套 Fat-JAR
      - classpath*:skills/
    disclosure: tools                      # tools（默认） | prompt-only
    collision-policy: first-wins           # first-wins（默认） | last-wins | fail-fast
    slash-commands: false                  # 默认 false；展开 /skill:<name> 斜杠命令
    strict: false                          # 默认 false；存在任何诊断问题时启动期 fail-fast
    max-resource-bytes: 256KB              # 可选；L3 read_skill_resource 单文件上限（默认 256KB，最小 1KB）
    search-threshold: 0                    # 默认 0（内联目录）；>0 时自动切为 BM25 search_skills
  workspace:
    path: ./workspace                      # 需类路径存在 ji-agent（否则启动期 fail-fast）
    tools: read-only                       # none（默认） | read-only | all
    confine: true                          # 默认 true
    load-resources: true                   # 默认 true
    bash-env-allowlist: []                 # 可选；免于 bash 环境清洗的变量名白名单
    inherit-full-bash-env: false           # 可选；true 则 bash 继承父进程全量环境（不推荐）
  session:
    dir: ./sessions                        # 需 ji-agent；使用自定义 SessionStore 时请移除
    fsync: false                           # 可选；每次 JSONL 追加后 fsync（默认 false）
    cwd: ./workspace                       # 写入 SessionHeader.cwd，默认回退到 ji.workspace.path
    compaction:
      enabled: true                        # 自动装配 Compactor 无损压缩拦截器
      model: reasoner                      # 可选：指定摘要模型（默认复用主模型）
      reserve-tokens: 16384
      keep-recent-tokens: 20000
      # context-window: 128000             # 可选；摘要模型上下文窗口覆盖值
  mcp:
    prefix-tool-names: true                # 可选：多服务时默认 true
    max-output-chars: 20000
    trust-annotations: false               # 可选；仅对完全可信的 MCP 服务端开启
    servers:
      docs:
        transport: http                    # 可选；也可由 url/command 自动推断
        url: https://mcp.example.com/mcp   # 自动推断 HTTP 传输
        headers: {}                        # 可选静态 HTTP 请求头
        timeout: 30s                       # 可选；请求超时（默认 30s）
        protocol: stateless                # auto（默认） | session | stateless
      git:
        command: mcp-git                   # 自动推断 STDIO 传输
        args: ["--stdio"]
        env: {}                            # 可选；STDIO 服务端环境变量
```

### 9.2 自动装配与扩展点说明

1. **多模型 Bean、`ModelsBuilderCustomizer` 与 `ModelRegistry`**：`ji.models.<name>` 会注册名为 `<name>` 的 `ChatModel` Bean（Bean 名冲突或多个 `primary: true` 时启动期 fail-fast；用户自定义 `@Bean ChatModel` 时自动让位），执行所有 `ModelsBuilderCustomizer` Bean（可定制 `HttpClient`/`RetryPolicy`），汇总所有 `ChatModel` Bean 到 `ModelRegistry`，并按 `@Order` 注入 `HttpInterceptor` Bean。
2. **Prototype `Agent.Builder`、单例 `Agent` 与 Micrometer `Observation`**：同时暴露 `@Scope("prototype") Agent.Builder`（便于按请求/租户派生）与单例 `Agent`，自动汇聚 `AgentTool<?>`、`AgentInterceptor`（含开启 `ji.session.compaction.enabled=true` 时注册的 `Compactor`，以及类路径存在 `ObservationRegistry` 时自动注册的 `ji.agent.run`/`ji.agent.model`/`ji.agent.tool` 观测拦截器）、`AgentPlugin`（含 `Workspace` 与声明式 `McpPlugin`）、`AgentEvent.Listener` Bean，并扫描非 `@Lazy` 单例服务上的 `@Tool` 方法（兼容 CGLIB 与 JDK 动态代理，跳过 `ScopedProxyFactoryBean`，重复工具名 fail-fast）。
   * **避免循环依赖**：如果一个声明了 `@Tool` 的 Spring Bean 同时需要注入 `Agent`，请对该依赖添加 `@Lazy Agent`，或关闭 `ji.agent.scan-tool-beans=false` 改为显式注册 `@Bean AgentTool<?>`。
3. **`SessionManager` 自动装配**：当容器中存在唯一 `Agent` 与 `SessionStore` 时自动装配 `SessionManager`（容器关闭时自动调用 `close()`），并自动挂载所有 `SessionEvent.Listener` 与 `SessionManagerBuilderCustomizer` Bean。
4. **条件装配与 fail-fast 诊断**：`ji-agent` 与 `ji-mcp` 均为可选 Starter 依赖。`Workspace` 由非空 `ji.workspace.path` 触发（`JsonlSessionStore` 由非空 `ji.session.dir` 触发）；配置任一项但缺 `ji-agent` 时启动期抛 `JiConfigurationException`（经 `JiFailureAnalyzer` 渲染可执行指引）。MCP 在未配置 `ji.mcp.servers.*` 时跳过装配；**已配置 servers 但缺 `ji-mcp`（或 MCP SDK）时启动期直接 fail-fast**。
5. **运行环境说明**：`ji-spring-boot-starter` 当前面向标准 JVM 运行时（Java 21+ 虚拟线程），暂未内置 GraalVM Native Image / Spring AOT 反射提示。

---

## 10. 错误码体系 (`JiException`) 与架构边界

### 10.1 `JiException.Code` 错误码对照

| 错误码 | 含义 | 可重试性 (`retryable()`) |
|---|---|---|
| `AUTH` | 缺少 API Key 或鉴权失败（HTTP 401/403） | 否（`withFallback` 可降级） |
| `PROVIDER` | 模型服务端 HTTP 4xx/5xx、网络故障或协议错误 | 429/5xx/网络抖动为 `true`，携带 `retryAfter()` |
| `TIMEOUT` | HTTP 或单次 Run 超时 | 传输超时在未输出前可重试/降级 |
| `ABORTED` | 被 `CancellationToken` 或 `session.abort()` 取消 | 否 |
| `BUDGET_EXCEEDED` | 超过 `maxTurns`、`maxTotalTokens` 或 `maxHandoffs` 预算 | 否 |
| `GUARDRAIL` | 触发并行输入护栏熔断（`Interceptors.parallelGuard`） | 否 |
| `INVALID_JSON` | JSON 序列化/反序列化或结构化输出解析失败 | 否 |
| `INVALID_CONFIG` | 模型/构建器配置非法 | 否 |
| `TOOL` | 工具参数校验、路径越狱或工具内部错误 | 否 |
| `SESSION` | 会话持久化、压缩或树操作失败 | 否 |
| `INTERNAL` | 内部未预期错误 | 否 |

### 10.2 ArchUnit 强制架构守卫

可通过 `./mvnw clean verify` 运行全部测试与 14 条 ArchUnit 架构守卫（位于 [ArchitectureTest.java](../arch-tests/src/test/java/io/github/bubbletea007/ji/arch/ArchitectureTest.java)）：
* `ji-agent-core` 强制执行 4 包单向 DAG（`ji.ai -> ji.core -> {ji.session, ji.middleware}`）与零后门约束（`ji.middleware` 仅能使用 `ji.ai`/`ji.core` 的 `public` API），严禁文件系统/子进程 I/O（`java.nio.file`、`java.io.File`、`FileInputStream/OutputStream/Reader/Writer`、`RandomAccessFile`、`ProcessBuilder`、`Runtime`、`Process`、`ProcessHandle`）、Spring、MCP SDK、`ji.acp`、`ji.eval`、OkHttp、Kotlin、SLF4J、Jackson 2；可选扩展模块（`ji-agent`、`ji-mcp`、`ji-acp`、`ji-eval`）彼此严格独立。
* 全 SDK 公共 API（含数组、父类、接口、递归泛型参数、`throws` 与注解）禁止暴露 `tools.jackson.*`、`com.fasterxml.jackson.*` 或 `io.modelcontextprotocol.*`。
* 核心与扩展模块公开具象类默认 `final`，禁止存在 `internal` 包，禁止包间循环依赖，禁止生产代码直接调用 `System.out` / `System.err`。

---

## 11. 生产可观测性与多租户安全实践

`ji-agent-core` 刻意保持零可观测性/日志框架依赖。生产应用只需在接入层通过 `AgentInterceptor` 与不可变 `Agent` / `Workspace` 组合，即可无侵入接入链路追踪、指标上报与多租户隔离。

### 11.1 可观测性接入（OpenTelemetry / Micrometer 桥接）

通过单个 `@Bean AgentInterceptor`（或 `Agent.builder().interceptor(...)`）同时包裹 `interceptRun`、`interceptModel` 与 `interceptTool`，即可将 `AgentResponse.Metrics` 与各阶段耗时无缝桥接到 OpenTelemetry 或 Micrometer：

```java
AgentInterceptor telemetry = new AgentInterceptor() {
    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        // 在整个 Run 外层开启 OpenTelemetry Span 或 Micrometer Observation
        AgentResponse res = next.proceed(call);
        AgentResponse.Metrics m = res.metrics();
        // 直接上报内核采集的零额外依赖指标：
        //   首字延迟 TTFT：  m.firstTokenMs()
        //   模型累计耗时：   m.modelDurationMs()
        //   工具累计耗时：   m.toolDurationMs()
        //   工具调用与错误： m.toolCalls()、m.toolErrors()
        //   Token 与缓存：   res.usage().input()、res.usage().output()、res.cacheHitRate()
        //   结束原因：       res.stopReason()
        return res;
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        // Span 属性建议：call.sessionId()、call.turn()、call.model().info().id()
        return next.proceed(call);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        // Span 属性建议：call.toolCall().name()、call.toolCall().id()、call.parentToolCallId()
        return next.proceed(call);
    }
};
```

如需采集底层 HTTP 传输指标（状态码、重试次数、厂商 `request-id` 响应头），可在 `ChatModel` 构建器或 Spring 容器中注册 `HttpInterceptor`。

### 11.2 多租户与安全检查清单

1. **共享不可变 `Agent`，按请求隔离可变态**：`Agent` 不可变且线程安全，适合作为单例复用；可信调用方身份（`tenantId`/`userId`）通过 `agent.stream(...).context(TENANT_ID, tenantId)` 注入（无 `ThreadLocal` 依赖、自动透传并发工具与子 Agent），租户专属工具、拦截器、`ChatOptions` 或 `CancellationToken` 同理按单次调用传入。
2. **租户工作区目录隔离**：使用 `Workspace tenantWs = baseWorkspace.resolve(tenantId)` 派生租户子工作区（会自动校验 `tenantId` 防止路径穿越，并隔离工作区文件与 `.ji/sessions`），同时保持默认 `confine = true`，阻止软链接与 `..` 逃逸出租户目录。
3. **最小权限工具与 `bash` 隔离**：生产环境默认使用 `Workspace.of(root)`（`ToolsMode.READ_ONLY`）。显式开启 `ToolsMode.ALL` 时务必注意：`bash` 工具在宿主机进程内执行（敏感环境变量默认已剥离，见 §8.1），但**不提供操作系统级沙箱**——应配合 `Approval` / `AgentInterceptor.guardTool(...)` 进行人工审批或命令拦截，并在容器 / microVM / 独立低权限 Worker 中运行。
4. **切勿跨租户共享可变缓存**：`Interceptors.cacheReadOnlyTools(...)` 会在内存中缓存只读工具返回结果，必须按租户或按 `AgentSession` 隔离实例，切勿注册为跨租户全局单例。
5. **配置硬预算护栏**：在 `Agent.builder()` 或 `application.yml` 的 `ji.agent.*` 中显式设定 `maxTurns`、`runTimeout`、`maxTotalTokens` 与 `maxHandoffs`，确保异常死循环或恶意输入按预期以 `JiException.Code.BUDGET_EXCEEDED` 或 `TIMEOUT` 终止。
6. **凭据与日志脱敏**：在自定义 `HttpInterceptor` 或 `AgentEvent.Listener` 中切勿打印原始 API Key 或租户鉴权头；租户链路追踪头建议通过 `HttpInterceptor` 或模型级静态 `headers` 透传。

### 11.3 已知边界与限制（0.5.0）

* **`JsonlSessionStore` 耐久性与并发边界**：采用单 JVM 分段锁叠加跨进程 `FileChannel.lock()` 全路径互斥，并在 JVM 异常崩溃后自动截断修复末尾残缺行；逐条 `fsync` 默认关闭以保证吞吐，强耐久场景可通过 `new JsonlSessionStore(dir, true)` 或 `ji.session.fsync: true` 显式开启。`appendIfLeaf(...)` 仅提供单写主机 O(1) 尾部条件追加，不提供跨主机分布式 fence。
* **MCP 能力范围**：`McpPlugin` 目前聚焦于 MCP **Tools**（`listTools`/`callTool`、annotations、分页及无状态 `2026-07-28` 回退），暂未集成 MCP resources、prompts、roots、sampling、elicitation。
* **ACP 能力范围**：`AcpServer` 支持 ACP v1 核心会话/流式/审批/配置/计划/Diff/客户端文件读写流程；`session/list` 暂不支持游标分页，且未实现服务端主动调用客户端 terminal API。
* **`@Tool` 扫描边界**：仅扫描 `public` 方法（兼容 JDK / CGLIB 代理后的公开接口/父类方法），且带参方法需开启 `-parameters` 编译参数。如需零反射注册，请使用 `AgentTool.of(name, desc, Schema, decoder, handler)` 或 `AgentTool.ofMap(...)`。
* **`Schema` 本地校验子集**：仅本地校验 strict-first LLM 子集（`type`、`properties`、`required`、`additionalProperties`、`items`、`enum`、`anyOf`、`pattern`、`minimum`/`maximum`）。通过 `Schema.fromMap(...)` 传入的 `oneOf`/`allOf`/`$ref`/`minLength`/`format` 等完整 Draft 2020-12 关键字会原样透传（同时 `strictCompatible()` 返回 `false`），但不会在本地校验。
* **`AgentSession` 生命周期**：`Agent` 不可变且线程安全，可全局单例共享；`AgentSession` 面向单所有权会话使用，`close()` 会优雅中止并阻塞等待在途 run 退出（自定义工具应尊重 `ctx.cancellation()`）。
* **持久化恢复范围**：仅顶层 toolCall 参与 checkpoint 状态机；嵌套 `ctx.callTool(...)` 返回 `ToolResult.suspended(...)` 会 fail-closed 转为 `ToolResult.error`。`AgentResponse` 新增 `logicalRunId` / `usageBreakdown` / `suspended`；迁移说明见 `CHANGELOG.md` 0.4.0。
* **会话淘汰**：`evictIdleOlderThan(...)` 与 `maxActiveSessions(...)` 均为拉式；内核不启动后台调度线程，且当所有活跃会话都在运行时，容量上限可能被短暂突破。
* **Spring Boot Starter 范围**：类路径存在 `ObservationRegistry` 时自动装配 Micrometer `Observation` 观测拦截器（`ji.agent.run`/`model`/`tool`），暂未内置 GraalVM Native/AOT 运行时提示。
