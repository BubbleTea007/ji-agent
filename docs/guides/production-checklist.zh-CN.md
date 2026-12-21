# 生产上线检查清单（多租户安全、链路追踪与运行边界）

[English](production-checklist.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

将基于 `ji-agent` 的业务服务推向生产环境前，请逐项核对本清单。

---

## 1. 多租户与安全隔离必查 6 项

* [ ] **全局复用单例 `Agent`，按请求隔离可变态**：`Agent` 与 `ChatModel` 不可变且线程安全，严禁在每次 HTTP 请求里重复 `new` 模型客户端。
* [ ] **用户/租户身份一律走 `RunContext`**：在网关或 Controller 层通过 `stream(...).context(TENANT_ID, tenantId)` 注入，严禁让大模型通过 `@Tool` 入参传 `userId`，也严禁在虚拟线程工具中依赖 `ThreadLocal`。
* [ ] **严禁跨租户共享 `cacheReadOnlyTools` 实例**：只读工具缓存按 `(工具名, 规范化参数)` 命中，跨租户共享会导致 A 租户读到 B 租户缓存结果；请按会话创建或在参数/Key 中包含租户隔离。
* [ ] **工作区目录严格按租户派生**：使用 `baseWs.resolve(tenantId)`（内置非法路径名校验）并保持默认 `READ_ONLY` + `confine = true`；未经容器/MicroVM `CommandRunner` 隔离前切勿对公网开放 `bash`。
* [ ] **外部 MCP 保持默认 `UNTRUSTED`**：除非是你团队自研可控的内部 MCP Server，否则不要开启 `trust-annotations: true`。
* [ ] **配齐四项硬预算**：生产必配 `maxTurns`、`runTimeout`、`maxTotalTokens`、`maxHandoffs`。

---

## 2. 可观测性接入（Micrometer 与 OpenTelemetry）

* **Spring Boot 4 自动埋点**：当类路径存在 `ObservationRegistry`（如引入 `spring-boot-starter-actuator`）时，`ji-spring-boot-starter` 会以 `@Order(Ordered.HIGHEST_PRECEDENCE)` 自动注册 **`ji.agent.run`**、**`ji.agent.model`** 与 **`ji.agent.tool`** 三层观测指标与 Trace Span（可通过 `ji.agent.observation.enabled: false` 关闭）。
* **通用 OpenTelemetry / 自定义监控桥接**：在任意框架中注册一个 `AgentInterceptor`，即可直接采集内核零依赖统计的 TTFT 首字延迟、分项 Token 账单与 KV-Cache 命中率：

```java
import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.ToolResult;

AgentInterceptor telemetry = new AgentInterceptor() {
    @Override
    public AgentResponse interceptRun(RunCall call, Chain<RunCall, AgentResponse> next) {
        AgentResponse res = next.proceed(call);
        AgentResponse.Metrics m = res.metrics();
        // 直接上报内核采集的核心指标：
        //   首字延迟 TTFT(ms): m.firstTokenMs()
        //   模型/工具累计耗时: m.modelDurationMs(), m.toolDurationMs()
        //   工具调用与报错数:  m.toolCalls(), m.toolErrors()
        //   前缀缓存命中率:    res.cacheHitRate()
        //   主/子代理分项账单: res.usage().totalTokens(), res.usageBreakdown()
        return res;
    }

    @Override
    public Message.Assistant interceptModel(ModelCall call, Chain<ModelCall, Message.Assistant> next) {
        // Span 标签建议：call.sessionId()、call.turn()、call.model().info().id()
        return next.proceed(call);
    }

    @Override
    public ToolResult interceptTool(ToolCall call, Chain<ToolCall, ToolResult> next) {
        // Span 标签建议：call.toolCall().name()、call.toolCall().id()、call.parentToolCallId()
        return next.proceed(call);
    }
};
```

---

## 3. Spring 线程池与日志 MDC 上下文传播

* `Agent` 默认使用轻量级 **Java 21 虚拟线程**执行 `completeAsync()` 与并发工具调用。
* Spring Boot 4 中 `ji.agent.executor-mode` 默认为 `auto`：当开启 `spring.threads.virtual.enabled=true` 时自动接管 Spring 的 `applicationTaskExecutor`；未开启虚拟线程时回退使用虚拟线程执行器（防止误用固定容量的小平台线程池导致嵌套工具死锁）。
* 即便走虚拟线程执行器（`auto` 回退或 `virtual` 模式），`JiAutoConfiguration` 也会自动将容器中的 Spring `TaskDecorator` Bean（用于跨线程复制 SLF4J MDC / TraceId / `SecurityContext`）包装到每个虚拟线程任务上；仅当你希望严格使用自定义 Spring `Executor` Bean 时再显式配置 `ji.agent.executor-mode: spring`。

---

## 4. 当前版本已知运行边界（`0.5.0`）

* **崩溃续跑为 At-Least-Once（至少一次）语义**：对 `INTERRUPTED` 会话调用无参 `resume()` 会重跑崩溃前未配对落盘的顶层工具，因此写操作工具应具备业务幂等性；嵌套工具 `ctx.callTool(...)` 不支持挂起审批。
* **`JsonlSessionStore` 仅限单机互斥**：使用本地 `FileChannel.lock()`，多实例集群部署请按 **[自定义数据库 / Redis `SessionStore`](custom-session-store.zh-CN.md)** 接入共享存储。
* **拉式空闲会话淘汰**：内核不偷偷启动后台定时线程；长驻服务请配置 `maxActiveSessions` 并由宿主定时任务调用 `sessions.evictIdleOlderThan(...)`（无状态集群可在每次请求末尾调 `evictIfIdle`）。
* **MCP 与 ACP 能力范围**：`ji-mcp` 当前聚焦于 **Tools**（`listTools`/`callTool`、双协议协商与分页）；`ji-acp` 覆盖 ACP v1 会话、流式输出、原生 Diff、权限弹窗与客户端文件读写。

---

**← 上一篇：** [单元测试、VCR 录制回放与 CI 评估门禁](testing-and-eval.zh-CN.md) · **下一篇 →** [Spring Boot `ji.*` 全量配置项参考](../reference/spring-properties.zh-CN.md)
