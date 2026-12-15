# ji-agent 工程与架构设计规范（AGENTS.md）

> 本文档是 `ji-agent` 的**最高优先级工程约束**。所有人工开发与 Coding Agent 在设计、重构、评审和编码前必须遵守；任何与本文冲突的“优化建议”默认拒绝。

---

## 1. 项目定位与技术栈

- **定位**：极简、纯 Java 21、零臃肿依赖的 AI Agent SDK（当前处于 `0.x` 演进期，目标 `1.0` 稳定）。
- **核心原则**：能力完备的前提下追求短小精悍、边界清晰、零三方泄漏；**不为了省行数破坏封装，也不为了假想需求过度抽象（YAGNI）**。
- **固定基线**：
  - Java 21（`maven.compiler.release=21`）、虚拟线程友好
  - Jackson 3（`tools.jackson.*`）。禁止在源码或公开 API 中直接使用 Jackson 2 类型；Jackson 3 传递引入的 `com.fasterxml.jackson.core:jackson-annotations:2.x` 是官方既定坐标，不属于违规
  - Spring Boot 4.2+（仅限 `ji-spring-boot-starter`）
  - 官方 MCP Java SDK 2.2+（仅限 `ji-agent` 的 `SdkMcpConnection` 内部适配）
  - Spotless + Palantir Java Format（4 空格缩进、120 列）

---

## 2. 模块拓扑与不可违背的依赖铁律（ArchUnit 强制守护）

### 2.1 发布模块与 JPMS 模块名（已锁定，禁止改动或制造 Split Package）

| Maven Artifact | 包归属 | `Automatic-Module-Name` |
|---|---|---|
| `ji-agent-core` | `ji.ai`, `ji.core`, `ji.session` | `io.github.bubbletea007.ji.core` |
| `ji-agent` | `ji.agent`, `ji.mcp` | `io.github.bubbletea007.ji.agent` |
| `ji-acp` | `ji.acp` | `io.github.bubbletea007.ji.acp` |
| `ji-eval` | `ji.eval` | `io.github.bubbletea007.ji.eval` |
| `ji-spring-boot-starter` | `ji.spring` | `io.github.bubbletea007.ji.spring` |

- **零 Split Package**：任意包只能归属唯一发布模块。
- **零 `.internal` 子包**：内部实现一律通过 **package-private（默认访问级别）** 隐藏，禁止新建 `*.internal` 包。

### 2.2 单向分层与隔离规则

1. **核心单向依赖**：`ji.ai` → `ji.core` → `ji.session`，严禁反向依赖与循环依赖。
2. **可选模块互相独立**：`ji-agent`、`ji-acp`、`ji-eval`、`ji-spring-boot-starter` 彼此不得互相强耦合（starter 仅在对应可选 `@AutoConfiguration` 中按 `@ConditionalOnClass` 引用）。
3. **核心零重依赖**：`ji-agent-core` 严禁依赖文件系统/子进程 I/O、MCP SDK、Spring、SLF4J、OkHttp、Kotlin、三方 AI SDK、JSON Schema 校验库、嵌入式 HTTP Server、`System.out/err`。
4. **公开 API 零三方泄漏**：所有 `public` 类/方法/构造器/字段的签名、泛型实参与注解中，禁止出现 `tools.jackson.*`、`com.fasterxml.jackson.*`、`io.modelcontextprotocol.*`、`org.springframework.*`。
5. **反射严格受限**：`java.lang.reflect` 仅允许用于 `Schema`、`TypeToken`、`JsonCodec`、`AgentTools`（用户显式 opt-in 的 `@Tool` 绑定）；`ji.agent` 严禁依赖反射或 `@Tool`。

---

## 3. 架构不变量（禁止“过度思考”改坏的刻意设计）

以下设计均已过充分权衡，**属于刻意架构选择，不是坏味道；除非用户明确指令推翻，禁止重构或合并**：

1. **单一 `AgentSession` 模型**：内存会话（`Agent.newSession`）与持久化会话（`SessionManager.open`）共用同一套 `AgentSession` 抽象。**禁止**拆出 `ManagedSession` / `SessionView` 双轨包装。
2. **三套 LLM 协议独立实现**：`OpenAiProtocols`、`AnthropicProtocol`、`GeminiProtocol` 保持各自独立演进，**禁止**抽取跨厂商的伪通用模板基类。
3. **职责边界清晰的内部拆分**：
   - `Run`（回合编排）与 `ToolBatch`（工具并发/审批/安全调度）分离；
   - `CassetteIo`（文件编解码）与 `VcrEngine`（回放状态机）分离；
   - `SessionEntry`（12 个强类型变体，含 `Checkpoint`）、`SessionLog`（锁边界）、`SessionManager.History`、`AgentRunner` 各自职责独立，不为了“减少文件/行数”强行揉成大类。
   - `SessionCheckpoint`（`ji.core` 值对象）与 `SessionEntry.Checkpoint`（`ji.session` 持久化）**组合而非字段复制**；`AgentSession` 只能通过 `History.checkpointView()/appendCheckpoint()` 访问，严禁 `ji.core` 依赖 `ji.session`。
   - **唯一控制条目 `SessionEntry.Checkpoint`**：彻底禁止 `Custom("ji.*")` 魔法控制字符串与 `details instanceof` 控制流；恢复三态为 `IDLE / SUSPENDED / INTERRUPTED`，由 `SessionLog` raw-branch scanner 产出 `SessionCheckpoint.View`，`ji.core.RunRecovery` 做纯分类/续跑计划（禁止调用 `SessionTree.projectWithIds()`）。持久化是 best-effort 前缀，工具执行恢复语义是 **at-least-once**（可能重跑未配对调用），绝不承诺 exactly-once 或跨主机 fencing。
4. **基础设施归属不变**：
   - `ToolSearch` 与高阶 `Interceptors` 留在 `ji-agent-core`；
   - `BoundedRegex` 留在 `ji.ai`（同时被 `Schema`、`StandardTools`、`Grader` 跨三模块复用）；
   - `AssistantStream.closeCompletedToolsBefore` 与 `AgentStream.onToolCall` 保持现有语义；
   - `AnnotatedToolRegistrar` 保持 `BeanDefinitionRegistryPostProcessor`。
5. **双栈 MCP 与不信任边界**：
   - `SdkMcpConnection` 同时支持 `SESSION` 与 `STATELESS`（及 `AUTO` 回退），全部隐藏在 `McpConnection` 之后；
   - MCP 工具注解默认使用 `AgentTool.Annotations.UNTRUSTED`（`readOnly=false, destructive=true, idempotent=false, openWorld=true`），仅当调用方显式 `withTrustAnnotations(true)` 或提供 `withAnnotationsMapper(...)` 时才覆盖。
6. **Spring Boot 4 四顶层 `@AutoConfiguration` 拓扑**：
   - `JiModelsAutoConfiguration`、`JiWorkspaceAutoConfiguration`、`JiMcpAutoConfiguration` 均声明 `before = JiAutoConfiguration.class`；
   - `JiAutoConfiguration` 声明 `after = TaskExecutionAutoConfiguration.class`；其嵌套 `MissingMcpDependencyConfiguration` / `MissingWorkspaceDependencyConfiguration` 由 Spring `processMemberClasses` 自动注册为 imported config（显式 `@Import` 可选且无副作用），必须保持常驻 fail-fast；
   - **`JiAutoConfiguration` 严禁 `import` `ji.agent.*` 或 `ji.mcp.*` 类型**，缺依赖检查只能使用 `@ConditionalOnClass(name = "...")` 字符串；
   - `JiProperties` 对可选模块枚举使用自有防腐枚举，禁止直接引用可选模块类型。

---

## 4. Java 21 API 设计与演进规则

### 4.1 `record` vs `final class` 边界

- **使用 `final class`**：含回调/可变协作对象的上下文帧（`AgentInterceptor.*Call`、`SessionInterceptor.*Call`）、高演进配置/选项（`ChatOptions`）、带资源/状态管理的运行时对象（`Agent`、`AgentSession`、`SessionManager`）。
- **保持 `record`**：领域和类型（`Message.*`、`Content.*`、`AssistantEvent.*`、`AgentEvent.*`、`SessionEvent.*`、`SessionEntry.*`）以及轻量值对象（`ModelInfo`、`Usage`、`AgentResponse`、`ToolResult`、`Prompt`、`ToolDefinition`、`Timeouts`、`RetryPolicy`、`McpConnection.ServerConfig.*` 等）。
- **禁止半吊子 ABI 冻结**：在 `0.x` 阶段，**不要**以“提前冻结 1.0 ABI”为由挑几个 `record` 改成 `final class`（制造不一致契约和大量样板代码）。全量 ABI 冻结统一在 `1.0-RC` 通过 `japicmp` / `revapi` 一次完成。
- **默认不可继承**：核心与扩展模块的公开具象类一律 `public final class`（仅 Spring `@AutoConfiguration` 类及显式设计为继承的 `abstract` 类如 `TypeToken` 例外）。

### 4.2 取消（`CancellationToken`）与并发

- **全链路透传**：所有可能阻塞的网络、进程、MCP 或结构化模型调用必须支持 `CancellationToken`，取消时统一抛出 `JiException(Code.ABORTED, ...)`。
- **不因单次取消破坏共享资源**：取消单次调用（如 `SdkMcpConnection.callTool`）不得关闭共享连接。
- **中断打断必须单出口 + 状态锁**：若通过 `Thread.interrupt()` 打断同步阻塞调用，必须：
  1. 用状态锁（`RUNNING` / `CANCELLED` / `COMPLETED`）杜绝 late-interrupt 竞态；
  2. 注册 `onCancel` 订阅后、发起调用前二次检查 `signal.isCancelled()`；
  3. 采用单出口处理结果与异常（禁止 `try` 内抛 `ABORTED` 再被 `catch` 捕获导致双重包装）；
  4. `finally` 中仅清理**本轮取消触发的中断位**，严禁泄漏中断位给复用线程，也严禁吞掉外部线程中断。
- **单一 `close()` 语义**：`AgentSession.close()` 永远表示彻底关闭该会话（从 `SessionManager` 活跃表移除），不引入隐式引用计数。

### 4.3 监听器与错误治理

- **Observer 绝不改变主流程**：所有事件监听器（`AgentEvent.Listener`、`SessionEvent.Listener`、`AgentSession.StateListener`）必须 fault-isolated；其内部调用 `onError.accept(err)` 时也必须再包一层 `try/catch (RuntimeException)`。
- **组合顺序铁律**：组合监听器时必须先用 `safe(listener, errorHandler)` 包装，再 `andThen(...)`，禁止把未包装的 listener 直接传给无 `onError` 的 `andThen` 导致错误回调丢失。
- **`SessionManager.Builder.onError` 语义**：未显式配置时默认继承 `agent.errorHandler()`；显式配置后按顺序组合多个 handler 并**替代**默认回退（避免同一 logger 重复记录）。

### 4.4 安全默认（不可降级）

- **HTTP 重定向防护**：`HttpClient` 强制 `HttpClient.Redirect.NEVER`（防止 302 泄漏 `Authorization` / API Key）；自定义 `HttpClient` 若配置非 `NEVER` 或同时配置 `httpProxy`，必须在 `build()` 时 fail-fast 抛 `JiException(Code.INVALID_CONFIG)`。
- **凭据脱敏**：所有可能含 `apiKey`、`headers`、`env`、`extraBody` 的配置类 `toString()` 必须对敏感 key 脱敏。
- **ReDoS 防护**：所有来自模型或外部不可信输入的正则必须通过 `BoundedRegex` 执行。
- **Workspace 隔离**：默认 `confine = true`（防路径穿越与符号链接逃逸），`bash` 默认脱敏敏感环境变量。

### 4.5 异常与 Spring 诊断

- **核心异常**：统一使用 `JiException` + 语义化 `Code`；捕获后重新包装前先判断 `if (e instanceof JiException)`，禁止无意义嵌套同类 `JiException`。
- **Spring 启动诊断**：`ji-spring-boot-starter` 中所有配置错误与缺依赖错误统一抛出 `JiConfigurationException(description, action)`（缺依赖用 `missingDependency(...)`，配置项缺失用双参构造），交由 `JiFailureAnalyzer` 渲染；禁止抛裸 `IllegalArgumentException` 绕过诊断。

### 4.6 持久化格式（JSONL v1）

- `SessionCodec` 保持手写零反射编解码（`JsonCodec.readMap`），天然忽略未知字段并将未知 `type` 落入 `SessionEntry.Unknown`。
- 任何持久化改动不得破坏 `SessionHeader.CURRENT_VERSION = 1` 的向前兼容与 DAG 投影/tombstone 语义。

---

## 5. 开发、评审与测试工作流红线

### 5.1 查证先行（严禁拍脑袋）

- 提出任何“缺失项”或重构建议前，**必须先在当前源码树 grep/核实**（例如 5 个模块的 `Automatic-Module-Name`、JSONL v1 向前兼容测试等均已存在，禁止重复造轮子或基于旧记忆误判）。
- 不允许以“顺手优化”名义夹带需求范围之外的风格改写或结构搬家。

### 5.2 测试规范

- **并发测试防单线程服务端死锁**：使用 JDK `com.sun.net.httpserver.HttpServer` 编写慢调用/取消/并发测试时，必须显式配置并发线程池（如 `server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())`）。
- **Spring 启动失败断言**：Bean 创建期抛出的 `JiConfigurationException` 通常会被 `BeanCreationException` 包装，测试须使用 `hasRootCauseInstanceOf(JiConfigurationException.class)` 并配合 `JiFailureAnalyzer` 验证渲染结果。
- **双协议实测**：涉及 MCP 传输/取消行为的改动，必须同时覆盖 `SESSION` 与 `STATELESS` 两种协议的真实集成测试，不能只测 fake `McpConnection`。

### 5.3 代码格式与验收门禁

- **Import 顺序**（由 Spotless 强制）：
  `java|javax|jakarta` → `org` → `com` → `io.modelcontextprotocol` → `tools` → `io.github.bubbletea007` → `static`（语义排序、通配符置后、无未使用 import）。
- **提交前必须通过**（Spotless 仅配置在发布模块；根 `ji-bom` 无该插件，使用全限定坐标）：
  ```bash
  ./mvnw -pl ji-agent-core,ji-agent,ji-acp,ji-eval,ji-spring-boot-starter,examples,arch-tests \
    com.diffplug.spotless:spotless-maven-plugin:3.12.0:apply
  ./mvnw verify
  ```
