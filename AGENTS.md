# ji-agent 工程与架构设计规范（AGENTS.md）

> 本文档是 `ji-agent` 的**最高优先级工程约束**。所有人工开发与 Coding Agent 在设计、重构、评审和编码前必须遵守；任何与本文冲突的“优化建议”默认拒绝。

---

## 1. 项目定位与技术栈

- **定位**：极简、纯 Java 21、零臃肿依赖的 AI Agent SDK（当前处于 `0.x` 演进期，目标 `1.0` 稳定）。
- **核心原则（四项可裁决准入红线；不为了省行数破坏封装，也不为了假想需求过度抽象 YAGNI）**：
  1. **概念最小化**：新增 `public` 类型前必须确认它代表无法由现有原语组合出的新语义。核心层收敛于少量正交原语（`ChatModel`、`Agent`、`AgentTool`、`AgentInterceptor`、`AgentPlugin`、`AgentSession`、`SessionStore`、`RunContext`、`CancellationToken`）；高层便捷入口（如 `ResumeInput.approve(...)`、`Agent.of(...)`）必须做到**零新概念**——只是现有原语的 1~3 行单向退化语法糖，不引入新状态、新生命周期或平行双轨抽象。
  2. **能力正交化**：任意两个能力可自由组合且互不知晓，禁止在内核为某个具体能力开后门（`ji.middleware` 仅能使用 `ji.core` 的 `public` API，`ToolBatch` 不耦合 `Approval`）。若新需求迫使在 `Run` 或 `AgentSession` 中写入 `if (x instanceof Y)`，说明正交性已破，必须先修正原语或拒绝方案。
  3. **模块内聚**：一起变化、共享同一依赖边界与使用场景的能力归入同一模块。仅在出现**新的三方/IO 依赖边界**（`ji-workspace`、`ji-skills`、`ji-codemode`、`ji-mcp`）或**独立部署形态**（`ji-acp`、`ji-eval`、`ji-spring-boot-starter`）时才拆分模块；禁止为了形式极简制造单类碎片模块，也禁止把重依赖塞入内核。
  4. **对外接口现代化**：遵循 Java 21 / Spring Boot 4 习惯——领域和类型用 `sealed interface` + `record` 支持模式匹配，易演进配置与运行时用 `final class` + `Builder`/`with*`；虚拟线程原生、显式 `CancellationToken`、零三方类型泄漏；公开 API 宁缺毋滥，不保留语义重叠的冗余重载。
- **固定基线**：
  - Java 21（`maven.compiler.release=21`）、虚拟线程友好
  - Jackson 3（`tools.jackson.*`）。禁止在源码或公开 API 中直接使用 Jackson 2 类型；Jackson 3 传递引入的 `com.fasterxml.jackson.core:jackson-annotations:2.x` 是官方既定坐标，不属于违规
  - Spring Boot 4.2+（仅限 `ji-spring-boot-starter`）
  - 官方 MCP Java SDK 2.2+（仅限独立模块 `ji-mcp` 的 `SdkMcpConnection` 内部适配）
  - GraalJS Community 25.6+（MIT / UPL-1.0，仅限独立模块 `ji-codemode` 的 `GraalJsRuntime` 内部适配）
  - SnakeYAML Engine 3.0+（Apache-2.0，仅限独立模块 `ji-skills` 的 `SkillFrontmatter` 内部适配）
  - Spotless + Palantir Java Format（4 空格缩进、120 列）

---

## 2. 模块拓扑与不可违背的依赖铁律（ArchUnit 强制守护）

### 2.1 发布模块与 JPMS 模块名（8 个实现模块纯星型拓扑 + 1 个零代码全家桶聚合模块 `ji-agent`，禁止制造 Split Package）

| Maven Artifact | 包归属 | `Automatic-Module-Name` |
|---|---|---|
| `ji-agent-core` | `ji.ai`, `ji.core`, `ji.session`, `ji.middleware` | `io.github.bubbletea007.ji.core` |
| `ji-workspace` | `ji.workspace` | `io.github.bubbletea007.ji.workspace` |
| `ji-skills` | `ji.skills` | `io.github.bubbletea007.ji.skills` |
| `ji-agent`（零源码全家桶聚合） | 无源码（聚合 `core` + `workspace` + `skills`） | `io.github.bubbletea007.ji.agent` |
| `ji-codemode` | `ji.codemode` | `io.github.bubbletea007.ji.codemode` |
| `ji-mcp` | `ji.mcp` | `io.github.bubbletea007.ji.mcp` |
| `ji-acp` | `ji.acp` | `io.github.bubbletea007.ji.acp` |
| `ji-eval` | `ji.eval` | `io.github.bubbletea007.ji.eval` |
| `ji-spring-boot-starter` | `ji.spring` | `io.github.bubbletea007.ji.spring` |

- **零 Split Package**：任意包只能归属唯一发布模块。
- **零 `.internal` 子包**：内部实现一律通过 **package-private（默认访问级别）** 隐藏，禁止新建 `*.internal` 包。
- **诚实依赖**：可选模块显式声明自身依赖（`ji-mcp` 依赖 MCP SDK，`ji-codemode` 依赖 GraalJS，`ji-skills` 依赖 `snakeyaml-engine`）；全家桶 `ji-agent` 仅做聚合传递，不夹带源码。

### 2.2 单向分层与隔离规则

1. **核心 4 包严格单向 DAG**：
   - `ji.ai` → `ji.core` → `ji.session`
   - `ji.ai` → `ji.core` → `ji.middleware`
   - 严禁反向依赖与循环依赖；`ji.core` **严禁**依赖 `ji.session` 或 `ji.middleware`；`ji.session` 与 `ji.middleware` 互相独立。
   - **零后门铁律**：`ji.middleware` 仅能使用 `ji.ai` 与 `ji.core` 的 `public` API，物理证明内置中间件与用户代码完全平权。
2. **可选模块纯星型互相独立**：`ji-workspace`、`ji-skills`、`ji-codemode`、`ji-mcp`、`ji-acp`、`ji-eval` 彼此零直接依赖，仅直接依赖 `ji-agent-core`；`ji-spring-boot-starter` 仅在各自独立 `@AutoConfiguration` 中通过 `@ConditionalOnClass` 按需集成。
3. **核心零重依赖**：`ji-agent-core` 严禁依赖文件系统/子进程 I/O（含 `java.nio.file`、`File`、`FileInputStream/OutputStream/Reader/Writer`、`RandomAccessFile`、`FileDescriptor`、`ZipFile`、`JarFile`、`ProcessBuilder`、`Runtime`、`Process`、`ProcessHandle`）、GraalVM Polyglot、MCP SDK、SnakeYAML、Spring、SLF4J、OkHttp、Kotlin、三方 AI SDK、JSON Schema 校验库、嵌入式 HTTP Server、`System.out/err`。
4. **公开 API 零三方泄漏**：所有 `public` 类/方法/构造器/字段的签名（含继承成员、泛型参数与边界、泛型数组、父类、接口、`throws` 与注解）中，禁止出现 `tools.jackson.*`、`com.fasterxml.jackson.*`、`io.modelcontextprotocol.*`、`org.graalvm.*`、`org.snakeyaml.*`、`org.springframework.*`（`ji.spring` 内标准 Spring 集成接口除外）。
5. **反射严格受限**：`java.lang.reflect` 仅允许用于 `Schema`、`SchemaDeriver`、`TypeToken`、`JsonCodec`、`AgentTools`（用户显式 opt-in 的 `@Tool` 绑定）；6 个可选扩展模块严禁依赖反射或 `@Tool`。

---

## 3. 架构不变量（禁止“过度思考”改坏的刻意设计）

以下设计均已过充分权衡，**属于刻意架构选择，不是坏味道；除非用户明确指令推翻，禁止重构或合并**：

1. **单一 `AgentSession` 模型**：内存会话（`Agent.newSession`）与持久化会话（`SessionManager.open`）共用同一套 `AgentSession` 抽象。**禁止**拆出 `ManagedSession` / `SessionView` 双轨包装。
2. **四套 LLM 协议独立实现**：`OpenAiChatProtocol`、`OpenAiResponsesProtocol`、`AnthropicProtocol`、`GeminiProtocol` 保持各自独立演进（仅共享纯工具类 `ProtocolSupport`），**禁止**抽取跨厂商的伪通用模板基类。
3. **微内核职责清晰拆分**：
   - `Run`（回合编排）、`RunPolicy`（不可变运行级预算/超时/执行模式，跨 Handoff 锁定不可降级）、`RunAccounting`（用量明细/预算熔断/指标）与 `ToolBatch`（纯工具并发/barrier/结算调度）分离；`ToolBatch` **不耦合** `Approval` 策略，只将恢复态决策透传到公开的 `ToolCall.resumedDecision()`，由 `Approval`（或自定义审批拦截器）统一处理；
   - `Handoff` 严格区分外层运行/会话级拦截器 + 锁定 `RunPolicy`/`Executor`（跨 Handoff 不可降级）与内层 Agent 级拦截器/身份（随目标专家切换）；
   - `AgentSession` 使用统一 `sealed` 生命周期闸门（含可等待的 `Mutating` 与 `Running`）与纯惰性、零提前副作用的对称双流恢复入口 `resume()` / `resume(ResumeInput)`；
   - `SessionCheckpoint`（`ji.core` 值对象）与 `SessionEntry.Checkpoint`（`ji.session` 持久化）**组合而非字段复制**；`AgentSession` 只能通过 `History.checkpointView()/appendCheckpoint()` 访问，严禁 `ji.core` 依赖 `ji.session`；
   - **线性 Append-Only 日志 + 前缀 `fork()`**：`SessionEntry` 精简为 6 个核心变体（`Message` / `Compaction` / `State` / `Checkpoint` / `UsageRecord` / `Unknown`），`SessionHeader` 承载 `parentSessionId` / `title` / `metadata`；不再保留原地 DAG 跳转或 `SessionInterceptor`；
   - **唯一控制条目 `SessionEntry.Checkpoint`**：彻底禁止 `Custom("ji.*")` 魔法控制字符串与 `details instanceof` 控制流；恢复三态为 `IDLE / SUSPENDED / INTERRUPTED`，由 `SessionLog` raw scanner 产出 `SessionCheckpoint.View`，`ji.core.RunRecovery` 做纯分类/续跑计划。持久化是 best-effort 前缀，工具执行恢复语义是 **at-least-once**（可能重跑未配对调用），绝不承诺 exactly-once 或跨主机 fencing。
4. **基础设施归属**：
   - `Interceptors`、`Compactor`、`ToolSearch`、`Bm25Index`、`Subagents` 归属 `ji-agent-core` 的 `ji.middleware` 包（零新增依赖、零核心后门）；
   - `Workspace`（文件工具/命令沙箱/`AGENTS.md`）与 `JsonlSessionStore` 归属 `ji-workspace`；`Skill`/`Skills`/`SkillSources`（基于 `snakeyaml-engine`）归属 `ji-skills`；
   - `BoundedRegex` 留在 `ji.ai`（超时统一抛出 `JiException(Code.TIMEOUT)`，被 `Schema`、`StandardTools`、`Grader` 跨模块复用）；
   - `AssistantStream.closeCompletedToolsBefore` 与 `AgentStream.onToolCall` 保持现有语义；
   - `AnnotatedToolRegistrar` 保持 `BeanDefinitionRegistryPostProcessor` + `Ordered.LOWEST_PRECEDENCE`，并保证 JDK/CGLIB AOP 代理安全与 `@RequestScope` / `@Lazy` 隔离告警。
5. **双栈 MCP 与不信任边界**：
   - `SdkMcpConnection` 位于独立模块 `ji-mcp`，同时支持 `SESSION` 与 `STATELESS`（及 `AUTO` 精准协议协商回退），两套 HTTP 传输均强制 `Redirect.NEVER`，全部隐藏在 `McpConnection` 之后；
   - MCP 工具注解默认使用 `AgentTool.Annotations.UNTRUSTED`（`readOnly=false, destructive=true, idempotent=false, openWorld=true`），仅当调用方显式 `withTrustAnnotations(true)` 或提供 `withAnnotationsMapper(...)` 时才覆盖。
6. **Spring Boot 4 五顶层 `@AutoConfiguration` 拓扑**：
   - `JiModelsAutoConfiguration`、`JiWorkspaceAutoConfiguration`、`JiSkillsAutoConfiguration`、`JiMcpAutoConfiguration` 均声明 `before = JiAutoConfiguration.class`；
   - `JiAutoConfiguration` 声明 `after = TaskExecutionAutoConfiguration.class`，直接暴露线程安全不可变单例 `Agent` Bean（按请求派生使用 `agent.toBuilder()`）与支持 `TaskDecorator` 透传的虚拟线程执行器；其嵌套 `Missing*DependencyConfiguration` 必须保持常驻 fail-fast（指标与链路采集交由用户自定义 `AgentInterceptor` Bean）；
   - **`JiAutoConfiguration` 与 `JiProperties` 严禁 `import` 任何可选扩展模块类型**，缺依赖检查只能使用 `@ConditionalOnClass(name = "...")` 字符串，`JiProperties` 对可选模块枚举使用自有防腐枚举。

---

## 4. Java 21 API 设计与演进规则

### 4.1 `record` vs `final class` 边界

- **使用 `final class`（包私有/私有构造器 + 共享 `CallMeta`）**：含回调/可变协作对象的上下文帧（`AgentInterceptor.*Call`、`AgentInterceptor.TurnOutcome`）、高演进配置/策略/响应对象（`ChatOptions`、`AgentResponse`、`RunPolicy`、`RetryPolicy`、`SandboxPolicy`）、带资源/状态管理的运行时对象（`Agent`、`AgentSession`、`SessionManager`）。
- **保持 `record`**：领域和类型（`Message.*`、`Content.*`、`AssistantEvent.*`、`AgentEvent.*`、`SessionEvent.*`、`SessionEntry.*`、`AcpClient.McpServerSpec.*`）以及稳定轻量值对象（`ModelInfo`、`Usage`、`ToolResult`、`Prompt`、`ToolDefinition`、`Timeouts`、`McpConnection.ServerConfig.*` 等）。
- **默认不可继承**：核心与扩展模块的公开具象类一律 `public final class`（仅 Spring `@AutoConfiguration` 类及显式设计为继承的 `abstract` 类如 `TypeToken` 例外）。

### 4.2 取消（`CancellationToken`）与并发

- **全链路透传**：所有可能阻塞的网络、进程、MCP 或结构化模型调用必须支持 `CancellationToken`，取消时统一抛出 `JiException(Code.ABORTED, ...)`。
- **定时器绝不阻塞**：`CancellationToken` 的全局超时调度器仅触发轻量派发，所有用户回调与流关闭必须在虚拟线程上执行，严禁阻塞单线程定时器。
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
- **凭据脱敏**：所有可能含 `apiKey`、`headers`、`env`、`extraBody` 的配置类（含 `ChatOptions`、`JiProperties`）`toString()` 必须对敏感 key 脱敏；`SecretRedactor` 不得误杀 LLM 合法字段（如 `max_tokens`、`prompt_tokens`、`total_tokens`）。
- **ReDoS 防护**：所有来自模型或外部不可信输入（含仓库内 `.gitignore`）的正则必须通过 `BoundedRegex` 或安全校验执行。
- **Workspace 隔离**：默认 `confine = true`（防路径穿越与符号链接逃逸），`bash` 默认脱敏敏感环境变量；Spring 空字符串配置项严禁挂载进程 CWD；`INVALID_CONFIG` 在运行期必须 fail-closed 透传，不得被 `ToolBatch` 吞成模型错误。

### 4.5 异常与 Spring 诊断

- **核心异常**：统一使用 `JiException` + 语义化 `Code`；捕获后重新包装前先判断 `if (e instanceof JiException)`，禁止无意义嵌套同类 `JiException`。
- **Spring 启动诊断**：`ji-spring-boot-starter` 中所有配置错误与缺依赖错误统一抛出 `JiConfigurationException(description, action)`（缺依赖用 `missingDependency(...)`，配置项缺失用双参构造），交由 `JiFailureAnalyzer` 渲染；禁止抛裸 `IllegalArgumentException` 绕过诊断。

### 4.6 持久化格式（JSONL v1）

- `SessionCodec` 保持手写零反射编解码（`JsonCodec.readMap`），天然忽略未知字段并将未知 `type` 落入 `SessionEntry.Unknown`。
- 保持 `SessionHeader.CURRENT_VERSION = 1` 的向前兼容；未知/历史条目类型以 `SessionEntry.Unknown` 安全跳过。

### 4.7 命名与参数风格一致性（ArchUnit 强制守护）

- **禁止 `Optional` 方法参数**：公开方法不得接受 `java.util.Optional` 参数（仅允许作为返回值）；可选输入使用可空类型或重载表达（由 ArchUnit `noPublicMethodsAcceptOptionalParameters` 强制检查）。
- **统一前缀约定**：不可变对象返回新实例的变换方法统一使用 `with*`（如 `withOnlyTools`、`withExcludedTools`、`withBearerToken`），禁止省略 `with` 或将其伪装为静态工厂；可变运行时对象的属性读写统一成对使用 `foo()` / `void setFoo(T)`（如 `steeringMode()` / `setSteeringMode(QueueMode)`），禁止混用返回 `this` 的裸名 setter。
- **多态配置使用 `sealed interface` + `record`**：互斥变体（如 `AcpClient.McpServerSpec` 的 `Stdio` / `Http`）禁止压平为带大量可空字段的宽 `record`，须拆分为 `sealed interface` 变体并在 `toString()` 中使用 `SecretRedactor` 脱敏。

---

## 5. 开发、评审与测试工作流红线

### 5.1 查证先行（严禁拍脑袋）

- 提出任何“缺失项”或重构建议前，**必须先在当前源码树 grep/核实**。
- 不允许以“顺手优化”名义夹带需求范围之外的风格改写或结构搬家。
- **评审收敛门槛（只拦 P0/P1）**：架构/代码评审默认只报告并修复真实高危问题——数据损坏、安全/沙箱逃逸、死锁/资源泄漏、并发竞态、明确违背公开契约；默认拒绝 P3 风格洁癖、微调 helper 拆分、假设性防御校验等低收益返工。

### 5.2 测试规范

- **并发测试防单线程服务端死锁**：使用 JDK `com.sun.net.httpserver.HttpServer` 编写慢调用/取消/并发测试时，必须显式配置并发线程池（如 `server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())`）。
- **Spring 启动失败断言**：Bean 创建期抛出的 `JiConfigurationException` 通常会被 `BeanCreationException` 包装，测试须使用 `hasRootCauseInstanceOf(JiConfigurationException.class)` 并配合 `JiFailureAnalyzer` 验证渲染结果。
- **双协议实测**：涉及 MCP 传输/取消行为的改动，必须同时覆盖 `SESSION` 与 `STATELESS` 两种协议的真实集成测试，不能只测 fake `McpConnection`。

### 5.3 代码格式与验收门禁

- **Import 顺序**（由 Spotless 强制）：
  `java|javax|jakarta` → `org` → `com` → `io.modelcontextprotocol` → `tools` → `io.github.bubbletea007` → `static`（语义排序、通配符置后、无未使用 import）。
- **提交前必须通过**（Spotless 仅配置在发布模块；根 `ji-bom` 无该插件，使用全限定坐标）：
  ```bash
  ./mvnw -pl ji-agent-core,ji-workspace,ji-skills,ji-agent,ji-codemode,ji-mcp,ji-acp,ji-eval,ji-spring-boot-starter,examples,arch-tests \
    com.diffplug.spotless:spotless-maven-plugin:3.12.0:apply
  ./mvnw verify
  ```
