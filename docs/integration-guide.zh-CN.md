# ji-agent 完整接入文档

[English](integration-guide.md) | **简体中文** | [返回 README](../README.zh-CN.md)

> `ji-agent` 的 Agent 执行循环、追加式树形会话、无损压缩与拦截器体系设计灵感源自 [pi (`earendil-works/pi`)](https://github.com/earendil-works/pi)，本文档所有接口、配置项与行为均严格对应当前仓库的实际实现。

---

## 目录

1. [环境要求与模块选型](#1-环境要求与模块选型)
2. [Maven 依赖引入](#2-maven-依赖引入)
3. [模型接入与容错路由 (`ji.ai`)](#3-模型接入与容错路由-jiai)
4. [构建 Agent、工具开发与结构化输出 (`ji.core`)](#4-构建-agent工具开发与结构化输出-jicore)
5. [流式事件、取消信号与预算护栏](#5-流式事件取消信号与预算护栏)
6. [生命周期拦截器与人工审批 (`AgentInterceptor` & `Approval`)](#6-生命周期拦截器与人工审批-agentinterceptor--approval)
7. [多轮会话、树形存储与无损压缩 (`AgentSession` & `ji.session`)](#7-多轮会话树形存储与无损压缩-agentsession--jisession)
8. [Workspace 沙箱工具、MCP、ACP 与评估套件 (`ji-agent`、`ji-acp`、`ji-eval`)](#8-workspace-沙箱工具mcpacp-与评估套件-ji-agentji-acpji-eval)
9. [Spring Boot 4 自动装配接入 (`ji-spring-boot-starter`)](#9-spring-boot-4-自动装配接入-ji-spring-boot-starter)
10. [错误码体系 (`JiException`) 与架构边界](#10-错误码体系-jiexception-与架构边界)

---

## 1. 环境要求与模块选型

* **JDK**：Java 21+
* **Spring Boot**（仅使用 Starter 时）：Spring Boot 4.x（当前对齐 `4.2.0`）

| 接入场景 | 需要引入的模块 |
|---|---|
| 纯内存 / 服务端无文件 I/O Agent | `ji-agent-core` |
| 需要本地工作区工具（`read`/`write`/`edit`/`ls`/`find`/`grep`/`bash`）、`AGENTS.md`/`SKILL.md`、JSONL 持久化 | `ji-agent`（传递依赖 `ji-agent-core`） |
| 需要连接 MCP Server | `ji-agent` + `io.modelcontextprotocol.sdk:mcp`（`ji-agent` 中声明为 `<optional>true</optional>`） |
| 将 Agent 通过 ACP v1 接入 JetBrains IDE / Zed | `ji-acp`（仅依赖 `ji-agent-core`，零新增运行时依赖） |
| Agent 测试、VCR 录制回放与 CI 评估门禁 | `ji-eval`（仅依赖 `ji-agent-core`，零 JUnit 或第三方依赖） |
| Spring Boot 4 应用自动装配 | `ji-spring-boot-starter`（可选再引入 `ji-agent` 启用 `Workspace`、`JsonlSessionStore` 与声明式 `McpPlugin`） |

核心包分层（由 ArchUnit 强制校验，零环依赖）：
* `ji.ai`：无状态模型客户端、协议实现、Schema、流式事件、取消令牌与异常。
* `ji.core`：不可变 `Agent`、`AgentSession`、`Handoff`、`ToolSearch`、`AgentTool`、`AgentInterceptor`、`Interceptors`、`Approval`、`SignalBus`。
* `ji.session`：追加式树形 `SessionManager`、`SessionStore`、`SessionInterceptor`、`Compactor`。
* `ji.agent` / `ji.mcp`：工作区插件 `Workspace`、`StandardTools`、`WorkspaceResources`、`JsonlSessionStore` 与 `McpPlugin`。
* `ji.acp`：零新增依赖的 ACP v1 NDJSON JSON-RPC 2.0 服务端（`AcpServer`、`AcpClient`、`AcpSessionFactory`）。
* `ji.eval`：零新增依赖的测试与评估套件（`MockChatModel`、`RecordingChatModel`、`RecordingTools`、`Grader`、`Eval`）。
* `ji.spring`：Spring Boot 4 自动配置与 `@ConfigurationProperties`。

---

## 2. Maven 依赖引入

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
  <!-- 必选：核心引擎（唯一运行时依赖为 tools.jackson.core:jackson-databind 3.x） -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- 可选：Workspace 工具集、JsonlSessionStore 与 MCP 桥接 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent</artifactId>
  </dependency>

  <!-- 可选：仅当使用 McpPlugin 连接真实 MCP Server 时显式添加 -->
  <dependency>
    <groupId>io.modelcontextprotocol.sdk</groupId>
    <artifactId>mcp</artifactId>
    <version>2.2.0</version>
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
ChatModel astra = Models.openai("gpt-6.2-astra")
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
ChatModel deepseek = Models.compatible("https://api.deepseek.com/v1", "deepseek-v4-pro")
        .provider("deepseek")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .timeout(Duration.ofSeconds(60))
        .build();
```

`Models.Builder` 同时支持 `.apiKeySupplier(Supplier<String>)`（动态密钥）、`.httpProxy("http://host:port")`、`.defaultMaxTokens(...)`、`.contextWindow(...)`、`.extraBody(key, value)`（所有厂商通用的模型级顶层 JSON 扩展参数，优先级低于单次请求 `ChatOptions.Builder.extraBody(...)`）与 `.interceptor(HttpInterceptor)`。

### 3.2 `HttpInterceptor` 传输层拦截

`HttpInterceptor` 环绕整个 HTTP + SSE 请求生命周期，认证头校验在拦截器链执行之后触发，因此可在拦截器中动态注入自定义认证头或修改请求体：

```java
ChatModel model = Models.compatible("https://gateway.example.com/v1", "my-model")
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
// 最多尝试 3 次（首次 + 最多 2 次重试），遵循服务端 Retry-After 头（支持秒数与 HTTP-date）
ChatModel resilient = primary
        .withRetry(3)
        .withFallback(backup);

// 按请求动态路由到不同物理模型
ChatModel router = ChatModel.routed(primary.info(), req ->
        req.context().messages().size() > 10 ? strongModel : fastModel);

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
* **可见性（`AgentTool.Exposure`）**：
  * `DIRECT`（默认）：对模型声明且允许工具内部通过 `ctx.callTool(name, args)` 嵌套调用。
  * `MODEL_ONLY`：仅对模型声明，禁止嵌套调用。
  * `DEFERRED`：默认不对模型声明，仅允许 `ctx.callTool(...)` 调用或通过 `session.setActiveTools(...)` 激活。
  * `HIDDEN`：完全隐藏且不可调用。
* **嵌套工具调用**：工具执行时调用 `ctx.callTool("other_tool", Map.of(...))` 会经过完整的参数校验、拦截器链与事件分发（最大嵌套深度 16），事件自动携带 `parentToolCallId`。

### 4.3 多 Agent 协作：子代理委派（`agent.asTool`）与平级交接（`Handoff`）

1. **子代理委派（`agent.asTool(...)`）**：任意 `Agent` 都可直接封装为另一个 `Agent` 的工具，自动继承父级 `CancellationToken`、`parentToolCallId` 并向上汇总 `Usage`：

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
        .build();

try (Handoff.Session session = Handoff.from(triage).maxHandoffs(5).newSession()) {
    session.run("订单 #42 被重复扣款了"); // triage 交接给 billing -> billing 回复
    // 此时 session.currentAgent() 为 billing，后续轮次直接路由给 billing
    session.run("这是我的付款凭证。");
}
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

### 4.5 多模态消息

```java
Message userMsg = Message.user(List.of(
        Content.text("描述这张图片中的内容"),
        Content.image(base64Data, "image/png")));
AgentResponse resp = agent.run(List.of(userMsg));
```

---

## 5. 流式事件、取消信号与预算护栏

### 5.1 流式回调与异步执行

```java
CancellationToken cancel = new CancellationToken();

AgentResponse response = agent.stream("分析当前架构")
        .onText(System.out::print)
        .onThinking(chunk -> System.out.print("[thinking] " + chunk))
        .onToolCall(tc -> System.out.println("\n[call] " + tc.name()))
        .onToolResult((tc, result) -> System.out.println("[done] " + tc.name() + " err=" + result.isError()))
        .withCancellation(cancel)
        .withOptions(ChatOptions.builder().temperature(0.2).build())
        .withTools(extraOneShotTool)
        .withInterceptor(extraOneShotInterceptor)
        .complete();

// 异步执行（基于虚拟线程，cancel(true) 会联动取消底层 CancellationToken）
CompletableFuture<AgentResponse> future = agent.stream("后台任务").completeAsync();
```

### 5.2 运行护栏、流式提前派发、`ToolSearch` 与内核指标

```java
Agent agent = Agent.builder(model)
        .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL) // 默认值；.readOnly() 幂等工具在流式块闭合时自动提前派发
        .plugin(ToolSearch.of(manyMcpTools))                 // 将海量工具标为 DEFERRED，仅暴露固定 search_tools/invoke_tool（保 KV-Cache）
        .maxTurns(20)                                        // 0 表示不限制
        .runTimeout(Duration.ofSeconds(60))                  // 单次运行总超时
        .maxTotalTokens(100_000)                             // 单次运行累计 Token 上限，超限抛 BUDGET_EXCEEDED
        .onEvent(event -> {
            // 全局容错事件监听器（覆盖 AgentStart/TurnStart/MessageStart/MessageUpdate/
            // MessageEnd/ToolExecutionStart/ToolExecutionProgress/ToolExecutionEnd/TurnEnd/AgentEnd/AgentFailed）
        })
        .build();

AgentResponse res = agent.run("排查故障原因");
AgentResponse.Metrics m = res.metrics(); // firstTokenMs, modelDurationMs, toolDurationMs, toolCalls, toolErrors, eagerToolHits
double cacheHitRate = res.cacheHitRate();

// 从共享单例 Agent 无副作用派生变体
Agent fastVariant = agent.toBuilder().model(fastModel).removeTool("bash").maxTurns(5).build();
```

> **内核级性能与准确率保障**：
> * `JsonCodec` 默认强制按字典序规范化序列化所有 Map 键，彻底避免三家协议、`loopGuard` 与 VCR 指纹的隐式缓存击穿；OpenAI Responses 将系统提示词前置为 `developer` 消息吃满前缀缓存；`AnthropicProtocol` 默认启用顶层自动 `cache_control`（可通过 `extraBody` 覆盖为 `ttl: "1h"` 等任意扩展参数）。
> * `ToolExecutionMode.PARALLEL` 下，标记 `.readOnly()`（`readOnly = true, idempotent = true`）的工具会在全部 4 种流式协议（OpenAI Chat Completions / Responses / Anthropic / Gemini）的 `ToolCallEnd` 闭合瞬间提前在虚拟线程起跑并施加写后读（RAW）屏障；包含 `.sequential()` 工具的混合批次采用分段屏障调度，不再整批退化为串行。
> * `ToolSearch` 内置零依赖驼峰/蛇形分词 + CJK 二元 Bigram 与 BM25 IDF 打分，并支持通过 `ToolSearch.Builder.retriever(...)` 插拔自定义检索器。
> * `Schema.validateToolArguments` 校验前自动执行无损标量强转（`"42"` → `42L`、`"3.5"` → `3.5`、`"true"` → `true`），未知工具调用按编辑距离自动提示最接近工具名（`Did you mean: "..."?`）。
> * 默认 `thinkingLevel` 为 `null`（遵循模型自身默认行为）；显式调用 `.thinkingLevel(ThinkingLevel.LOW / MEDIUM / HIGH / MAX / OFF)` 才会覆盖下发。

---

## 6. 生命周期拦截器与人工审批 (`AgentInterceptor` & `Approval`)

### 6.1 四阶段栈式拦截器（`AgentInterceptor` 与 `Interceptors`）

执行流按 `interceptRun → interceptTurn → interceptModel → interceptTool` 严格栈式嵌套，`AgentInterceptor` 保持纯粹的四阶段 SPI 与函数式适配器，所有开箱即用的生产运行时中间件统一收口在 `Interceptors` 中：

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

`Approval` 本身就是一个 `AgentInterceptor`，既可全局注册到 `Agent.Builder`，也可通过 `.withInterceptor(approval)` 挂载到单次请求：

```java
SignalBus bus = new SignalBus();

Approval approval = Approval.builder(
                Approval.viaSignalBus(
                        bus,
                        req -> {
                            // 将审批请求推送给前端/IM/回调队列
                            // req.requestId(), req.toolName(), req.arguments(), req.annotations()
                        },
                        Duration.ofMinutes(5)))
        .forDestructive() // 也可使用 .skipReadOnly() / .forTools("bash", "write") / .when(predicate)，不加条件默认拦截全部工具
        .build();

// 外部收到用户确认后投递决定（线程安全，支持先投递后等待与先等待后投递）：
Approval.decide(bus, requestId, Approval.Decision.approved());
// 或修改参数后放行：Approval.Decision.approvedWithArguments(modifiedArgs)
// 或拒绝并让模型继续：Approval.Decision.denied("参数不合规")
// 或拒绝并立即终止本轮 Run：Approval.Decision.deniedAndTerminate("高危操作已中止")
```

---

## 7. 多轮会话、树形存储与无损压缩 (`AgentSession` & `ji.session`)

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

    // 取消当前执行 / 重置历史 / 内存分叉
    session.abort();
    session.waitForIdle();
}
```

### 7.2 追加式树形持久化（`SessionManager` + `JsonlSessionStore`）

所有会话事件仅以追加方式写入 JSONL 文件（不会破坏历史分支），单条记录支持未知条目类型前向兼容（`SessionEntry.Unknown`），并在进程异常退出残留尾部半行时自动截断自愈：

```java
SessionStore store = new JsonlSessionStore(Path.of("./sessions"));

try (SessionManager sessions = SessionManager.builder(agent, store)
                .cwd(Path.of(".").toAbsolutePath().toString())
                .modelRegistry(ModelRegistry.of(primaryModel, fastModel))
                .interceptor(SessionInterceptor.aroundCompact((call, next) -> {
                    // 在调用摘要模型之前触发：返回 Optional.empty() 可取消压缩，
                    // 或通过 call.withCompaction(custom) 替换自定义摘要
                    return next.proceed(call);
                }))
                .onEvent(ev -> {
                    // 监听 Started / StateChanged / Compacted / CompactFailed /
                    // TreeNavigated / Forked / Renamed / Reset / Closed
                })
                .build();
        AgentSession session = sessions.open("session-1")) {

    session.run("方案 A：实现认证模块。");
    String checkpoint = sessions.leafId("session-1");
    session.run("沿着方案 A 继续细化。");

    // 1) 无损回到检查点，可选记录分支摘要
    sessions.navigateWithSummary(session, checkpoint, "已评估方案 A。", null);
    session.run("改为方案 B。");

    // 2) 从任意节点分叉为独立新会话
    try (AgentSession forked = sessions.fork(session, checkpoint, "session-1-fork")) {
        forked.run("在分叉会话中探索方案 C。");
    }

    // 3) 标签、重命名、非破坏性上下文编辑、辅助用量记账与树查看
    sessions.appendLabel("session-1", checkpoint, "auth-checkpoint");
    sessions.rename(session, "认证模块设计讨论");
    sessions.appendContextEdit("session-1", checkpoint, null); // null 表示在后续上下文中隐藏该条
    sessions.appendCustom("session-1", "audit", Map.of("reviewer", "alice"));
    sessions.appendUsage("session-1", "classifier", "openai", "gpt-6-luna", new Usage(120, 20, 0, 0, 0, 140));
    Usage total = sessions.totalUsage("session-1"); // 自动汇总主对话、压缩、分支摘要、子代理及 appendUsage 用量
    List<SessionManager.TreeNode> tree = sessions.tree("session-1");
}
```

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

## 8. Workspace 沙箱工具、MCP、ACP 与评估套件 (`ji-agent`、`ji-acp`、`ji-eval`)

### 8.1 `Workspace` 插件

`Workspace` 实现了 `AgentPlugin`，一次性将沙箱工具集、资源发现与会话存储组合到 `Agent`：

```java
Workspace ws = Workspace.of(Path.of("./repo"))
        .readOnly()                       // ALL / READ_ONLY / NONE
        .confine(true)                    // 默认 true：禁止路径穿越与链式/悬空符号链接越狱
        .loadResources(true)              // 自动加载根目录 AGENTS.md / CLAUDE.md 及 .pi/skills、.agents/skills 下的 SKILL.md
        .sessionsDirectory(Path.of("./sessions"));

Agent agent = Agent.builder(model)
        .plugin(ws)
        .build();

// 直接基于同一个 Workspace 共享的 JsonlSessionStore 创建 SessionManager
try (SessionManager sessions = ws.sessions(agent).build()) {
    // 派生隔离的子工作区（如多租户目录），自动校验非法路径名
    Workspace tenantWs = ws.resolve("tenant-a");
}
```

`StandardTools` 工具清单：
* **只读工具（`READ_ONLY`）**：`read`（支持文本行范围切片与图片 Base64 多模态读取）、`ls`、`find`（glob 过滤并自动遵循层级 `.gitignore`/`.ignore`）、`grep`（正则搜索，自动遵循层级 `.gitignore`/`.ignore`，支持 `glob` 过滤、`contextLines` 上下文行与上限保护）。
* **读写与命令工具（`ALL` 额外包含）**：`write`、`edit`（精确匹配 + 唯一行级空白容错回退、保留 CRLF 并回显 Unified Diff）、`bash`（`/bin/sh -c` 执行，支持流式进度回传、超时终止与取消强杀）。

### 8.2 MCP 协议桥接（`McpPlugin`）

需在项目中显式引入 `io.modelcontextprotocol.sdk:mcp` 依赖。支持 Stdio 与 Streamable HTTP 两种传输方式，支持传统有状态协议与无状态 `2026-07-28` 协议（`Protocol.AUTO` 自动回退协商，或 `.stateless()` 直连 `server/discover`），自动处理 `listTools` 分页、透传 MCP `ToolAnnotations` 到 `AgentTool.Annotations`、对含非法入参名（如 `$vectorSearch`）的工具自动降级为 `Exposure.DEFERRED` 避免触发模型 400 拒绝，并对超长输出执行总量截断保护（默认 20,000 字符）：

```java
try (McpPlugin mcp = McpPlugin.connect(
                McpConnection.ServerConfig.Stdio.of("fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."),
                McpConnection.ServerConfig.Http.withBearerToken("remote", "https://mcp.example.com/mcp", () -> token)
                        .stateless()) // 可选：直连无状态 MCP 2026-07-28（默认 AUTO 自动协商）
        .prefixToolNames(true)
        .maxOutputChars(20_000)) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .build();
    System.out.println(agent.run("列出远程 MCP 提供的工具并执行检查").text());
}
```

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
* **`RecordingChatModel`**：VCR 风格 JSONL 磁带录制/回放包装器（`record`、`replay`、`auto`），冻结模型响应，支持按请求 SHA-256 指纹匹配（`MatchMode.BY_REQUEST`，天然支持并发）与顺序回放（`MatchMode.SEQUENTIAL`）。
* **`RecordingTools`**：与 `RecordingChatModel` 镜像对称的工具级 VCR 拦截器（`record`、`replay`、`auto`、`.onlyTools(...)`、`.excludeTools(...)`），冻结外部工具 I/O，用同一份生产快照离线回归新 Prompt、新模型或新压缩策略。
* **`Grader`**：可组合 `@FunctionalInterface`，内置输出检查（`contains`、`matches`、`exactMatch`）、工具轨迹检查（`calledTool`、`notCalledTool`、`calledToolsInOrder`、`toolArgumentsMatch`、`noToolErrors`）、预算检查（`withinTurns`、`withinTokens`、`withinDuration`）以及结构化大模型裁判（`llmJudge(judgeModel, rubric, passThreshold)`）。
* **`Eval`**：基于虚拟线程的并发数据集执行器（支持 `.target(AgentRunner)` 或自定义 `.task(Function<Eval.Case, AgentResponse>)`），生成带可读 `summary()`（含 `cacheHit%`）与 `assertPassRate(double)` / `assertAllPassed()` 门禁断言的 `Eval.Report`。

```java
Eval.Report report = Eval.suite("support-eval")
        .target(Handoff.from(triage))
        .grader(Grader.noToolErrors())
        .grader(Grader.withinTurns(5))
        .grader(Grader.llmJudge(judgeModel, "回答准确且礼貌"))
        .addCase("refund", "订单 #42 重复扣款", Grader.calledToolsInOrder("transfer_to_billing", "refund"))
        .addCase("faq", "退货周期几天？", Grader.contains("7 天"))
        .concurrency(4)
        .run()
        .assertPassRate(0.95);
```

---

## 9. Spring Boot 4 自动装配接入 (`ji-spring-boot-starter`)

引入 `ji-spring-boot-starter` 后，Spring Boot 4 自动加载 `JiAutoConfiguration`，并内置 `META-INF/spring-configuration-metadata.json` 提供 IDE 配置补全。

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
      extra-body:
        thinking:
          type: enabled
      reasoning: true
      default-max-tokens: 8192
      context-window: 1000000
      timeout: 60s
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
    max-turns: 50                          # 默认 50（0 表示不限）
    run-timeout: 120s
    max-total-tokens: 0                    # 默认 0（0 表示不限）
    max-tokens: 4096
    temperature: 0.2
    scan-tool-beans: true                  # 默认 true：自动扫描声明了 @Tool 的非 @Lazy 单例 Bean
  workspace:
    path: ./workspace                      # 配置后且类路径存在 ji-agent 时自动装配 Workspace Bean
    tools: read-only                       # none（默认） | read-only | all
    confine: true                          # 默认 true
    load-resources: true                   # 默认 true
  session:
    dir: ./sessions                        # 配置后自动装配 JsonlSessionStore；未配但有 Workspace 时复用 <workspace>/.ji/sessions
    cwd: ./workspace                       # 写入 SessionHeader.cwd，默认回退到 ji.workspace.path
    compaction:
      enabled: true                        # 自动装配 Compactor 无损压缩拦截器
      model: reasoner                      # 可选：指定摘要模型（默认复用主模型）
      reserve-tokens: 16384
      keep-recent-tokens: 20000
  mcp:
    prefix-tool-names: true                # 可选：多服务时默认 true
    max-output-chars: 20000
    servers:
      docs:
        url: https://mcp.example.com/mcp   # 自动推断 HTTP 传输
        protocol: stateless                # auto（默认） | session | stateless
      git:
        command: mcp-git                   # 自动推断 STDIO 传输
        args: ["--stdio"]
```

### 9.2 自动装配与扩展点说明

1. **多模型 Bean 与 `ModelRegistry`**：`ji.models.<name>` 会注册名为 `<name>` 的 `ChatModel` Bean，并自动汇聚到 `ModelRegistry` Bean；全局 `HttpInterceptor` Bean 会自动按 `@Order` 注入所有托管模型。
2. **`Agent` 自动汇聚**：自动装配所有 `AgentTool<?>`、`AgentInterceptor`（含开启 `ji.session.compaction.enabled=true` 时自动注册的 `Compactor`）、`AgentPlugin`（含自动创建的 `Workspace` 与配置 `ji.mcp.servers.*` 时自动连接的 `McpPlugin`）、`AgentEvent.Listener` Bean，并扫描非 `@Lazy` 单例服务上的 `@Tool` 方法（兼容 CGLIB 与 JDK 动态代理）。
   * **避免循环依赖**：如果一个声明了 `@Tool` 的 Spring Bean 同时需要注入 `Agent`，请对该依赖添加 `@Lazy Agent`，或关闭 `ji.agent.scan-tool-beans=false` 改为显式注册 `@Bean AgentTool<?>`。
3. **`SessionManager` 自动装配**：当容器中存在唯一 `Agent` 与 `SessionStore` 时自动装配 `SessionManager`（容器关闭时自动调用 `close()`），并自动挂载所有 `SessionInterceptor` 与 `SessionEvent.Listener` Bean。
4. **条件退让**：未引入可选依赖 `ji-agent` 或 MCP SDK 时，Starter 自动跳过 `Workspace`、`JsonlSessionStore` 与 `McpPlugin`，仅装配核心 `ChatModel` / `Agent` / `Compactor` / `ModelRegistry`。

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

可通过 `./mvnw clean verify` 运行全部测试与 10 条 ArchUnit 架构规则（位于 [ArchitectureTest.java](../arch-tests/src/test/java/io/github/bubbletea007/ji/arch/ArchitectureTest.java)）：
* `ji-agent-core` 禁止依赖 `java.nio.file`、`java.io.File`、`ProcessBuilder`、`Runtime`、Spring、MCP SDK、`ji.acp`、`ji.eval`、OkHttp、Kotlin、SLF4J、Jackson 2；可选扩展模块（`ji.agent`、`ji.mcp`、`ji.acp`、`ji.eval`）彼此严格独立。
* 全 SDK 公共 API（含方法参数、返回值、字段及递归泛型参数）禁止暴露 `tools.jackson.*` 或 `io.modelcontextprotocol.*`。
* 禁止存在 `internal` 包，禁止包间循环依赖，禁止生产代码直接调用 `System.out` / `System.err`。
