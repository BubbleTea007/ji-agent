# 会话模型与可信上下文（`Agent`、`AgentSession`、`SessionManager`、`RunContext`）

[English](sessions-and-context.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

只要分清 **`Agent`、`AgentSession`、`SessionManager`、`RunContext`** 四个核心对象的职责边界，你就能在并发安全、多轮对话持久化与多租户权限隔离上做到零踩坑。

---

## 1. 选型决策表：我的接口该用哪个入口？

| 业务接口形态 | 推荐调用入口 | 线程安全与生命周期 | 是否落盘持久化 |
|---|---|---|---|
| **无状态单次接口**（文本提取、智能审核、结构化分类） | `agent.run(...)` 或 `agent.stream(...)` | `Agent` 不可变且绝对线程安全，全局创建一个单例 Bean 供所有请求并发调用 | 否（无状态） |
| **CLI / 桌面客户端 / 单节点内存长连接对话** | `agent.newSession()` → `AgentSession` | 单会话单所有权；`close()` 时自动中止在途请求 | 否（纯内存） |
| **多实例微服务 HTTP 多轮对话、崩溃续跑、跨 Pod 审批** | `sessions.open(sessionId)` → `AgentSession` | `SessionManager` 全局单例，内置活跃会话缓存与空闲淘汰 | **是**（插拔 `SessionStore` 接 DB / Redis / JSONL） |
| **向工具安全传递当前登录的 `userId` / `tenantId`** | `stream(...).context(KEY, val)` → `RunContext` | 绑定单次运行，自动穿透虚拟线程并发工具与子 Agent | 永不混入大模型提示词历史 |

---

## 2. 统一的 `AgentSession` 与运行中实时转向

内存会话（`agent.newSession()`）与持久化会话（`sessions.open("chat-42")`）共用**同一个 `AgentSession` 类**，没有任何双轨包装：

```java
try (AgentSession session = agent.newSession("chat-42")) {
    // 1. 发起多轮对话
    session.run("帮我排查结算接口的 Top 3 性能瓶颈。");

    // 2. 当长任务正在另一线程执行时，支持实时注入转向指令或排队追问：
    session.steer("先只看 PostgreSQL 锁等待问题。"); // 批内（串行调用间或并发屏障段间）立即打断并按新方向执行
    session.followUp("最后给出索引变更 SQL。");      // 等当前任务自然结束后自动作为下一轮输入

    // 3. 动态切换模型、思考深度与可见工具集（若由 SessionManager 打开，状态自动落盘）
    session.setModel(strongModel);
    session.setThinkingLevel(ThinkingLevel.HIGH);
    session.setActiveTools(List.of("lookup_query_plan", "explain_sql"));
}
```

---

## 3. 线性追加式日志与无损前缀分叉 `fork()`

通过 `SessionManager` 托管的会话只以追加（Append-Only）方式写入 6 种精简的 `SessionEntry` 记录：
`Message` · `Compaction` · `State` · `Checkpoint` · `UsageRecord` · `Unknown`（向前兼容兜底）。

当用户在前端点击“重新编辑上一条消息”或“对比两种方案”时，无需原地篡改历史，直接从任意历史位点 `fork()` 出一条干净的新分支：

```java
try (SessionManager sessions = SessionManager.builder(agent, store)
        .maxActiveSessions(1_000) // open/fork 时自动机会式淘汰最久空闲会话，防内存泄漏
        .build()) {

    AgentSession main = sessions.open("design-1");
    main.run("设计一套统一认证架构。");
    String branchPoint = sessions.leafId("design-1");

    main.run("按有状态服务端 Session 细化。");

    // 从 branchPoint 无损分叉出新会话探索另一方向，原 design-1 历史丝毫不受影响：
    try (AgentSession alt = sessions.fork(main, branchPoint, "design-1-jwt")) {
        alt.run("改为按无状态短周期 JWT 方案细化。");
    }

    // 宿主定时触发空闲清理（内核不偷偷启动后台守护线程）：
    sessions.evictIdleOlderThan(Duration.ofMinutes(30));
}
```

---

## 4. 可信上下文 `RunContext`（为什么绝不能用 `ThreadLocal` 或工具入参传 `userId`？）

在企业级多租户系统中，最常见的两个严重安全隐患：
1. **把 `userId` / `tenantId` 当作 `@Tool` 参数让大模型传**：一旦遭遇提示词注入，大模型就会传入别人的 `userId` 造成越权数据泄漏。
2. **存在 `ThreadLocal` 里**：`ji-agent` 的并行工具批次与异步 `Subagents` 运行在 Java 21 虚拟线程上，`ThreadLocal` 跨线程即丢失。

`RunContext` 从根源上解决了这两个问题：

```java
// 1. 定义全局静态强类型 Key：
//    Key.of(...)    -> 自动向并发虚拟线程工具、agent.asTool() 与异步 Subagents 继承透传（适合 userId/tenantId）
//    Key.local(...) -> 严格限制在单次 Run 内不向子代理泄漏（适合自定义拦截器内部状态计数）
public static final RunContext.Key<String> TENANT_ID = RunContext.Key.of("tenantId");
public static final RunContext.Key<Long> START_NANOS = RunContext.Key.local("startNanos");

// 2. 在 Controller 入口从网管/登录态注入（agent.stream 与 session.stream 均支持）：
AgentResponse res = session.stream(userMessage)
        .context(TENANT_ID, authenticatedTenantId)
        .complete();

// 3. 在任意 @Tool 方法或 AgentInterceptor 中直接作为参数获取：
@Tool(value = "查询当前租户账单列表", readOnly = true)
public List<String> listInvoices(RunContext ctx) {
    String tenantId = Objects.requireNonNull(ctx.get(TENANT_ID), "未登录调用");
    return invoiceRepo.findByTenant(tenantId);
}
```

---

**← 上一篇：** [架构分层、模块选型与执行生命周期](architecture-and-modules.zh-CN.md) · **下一篇 →** [工具开发与渐进式发现选型](tools-and-discovery.zh-CN.md)
