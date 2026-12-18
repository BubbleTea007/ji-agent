# 人机协同审批实战（`Approval`、`SignalBus` 与跨实例 `ResumeInput`）

[English](human-in-the-loop.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

当大模型准备执行退款、删改数据库、发送外部邮件或执行不可信 MCP 工具时，往往必须经过人工二次确认。`ji-agent` 基于同一个 `Approval` 拦截器提供**实时内存审批**与**跨重启持久化挂起恢复**两种模式。

---

## 1. 两种审批模式怎么选？

| 对比维度 | 模式 A：单机实时审批（`SignalBus`） | 模式 B：持久化挂起恢复（`Approval.durable()`） |
|---|---|---|
| **等待期间资源占用** | 虚拟线程在内存挂起等待（有超时上限） | **立即结束本次调用返回**（`res.isSuspended() == true`），**零挂起线程** |
| **支持审批耗时几小时 / 服务重启不丢？** | 否（仅限单 JVM 内存） | **是** —— 挂起现场作为 `SessionEntry.Checkpoint` 落盘到 `SessionStore` |
| **支持 Kubernetes 多 Pod 无状态负载均衡？** | 需要网关把审批回调路由回原 JVM | **原生支持** —— 任意共享同一数据库 `SessionStore` 的 Pod 都能通过乐观锁恢复执行 |
| **适用场景** | CLI 终端确认、桌面客户端、IDE 插件 | Web HTTP 接口、飞书/钉钉/企微审批卡片回调、工单流转系统 |

---

## 2. 模式 B（服务端推荐）：跨 Pod 持久化挂起与 HTTP `/approve` 接口闭环

```mermaid
sequenceDiagram
    participant UI as 前端弹窗 / 飞书审批卡片
    participant PodA as Pod A (POST /chat)
    participant DB as SessionStore (PostgreSQL / JSONL)
    participant PodB as Pod B (POST /approve)

    UI->>PodA: POST /sessions/s1/chat ("帮我把重复扣款的订单 ORD-42 退掉")
    PodA->>DB: 写入 User + Assistant(调用 refundOrder) + Checkpoint(SUSPENDED)
    PodA-->>UI: 202 Accepted { suspended: true, pendingTools: [{ toolCallId, toolName, arguments }] }
    Note over PodA: Pod A 释放会话内存，不占用任何线程资源
    UI->>PodB: POST /sessions/s1/approve { toolCallId: "call_1", approved: true }
    PodB->>DB: open("s1") + appendIfLeaf 乐观锁原子认领 (CLAIMED)
    PodB->>PodB: 真正执行 refundOrder() 并把结果交给大模型汇总
    PodB->>DB: 追加 ToolResult + 最终 Assistant 回复
    PodB-->>UI: 200 OK { suspended: false, reply: "订单 ORD-42 已完成退款。" }
```

### 完整服务端闭环代码（直接对接你的 Controller / Service）

```java
import java.util.List;
import java.util.Map;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.session.SessionManager;

// 1. 在构建 Agent 时挂载 Approval.durable()：
Agent agent = Agent.builder(model)
        .toolsFrom(billingTools) // refundOrder 方法上标有 @Tool(destructive = true)
        .interceptor(Approval.durable()
                .forDestructive() // 也可按名称指定 .forTools("refundOrder") / .skipReadOnly() / .when(pred)
                .build())
        .build();

// 2. 接口一：发起对话；若触发高危工具则立即返回待审批工具详情供前端渲染卡片
public ApiReply chat(SessionManager sessions, String sessionId, String userPrompt) {
    AgentSession session = sessions.open(sessionId);
    try {
        AgentResponse res = session.run(userPrompt);
        if (res.isSuspended()) {
            AgentSession.PendingExecution pending = session.pendingExecution().orElseThrow();
            return ApiReply.suspended(pending.toolCalls()); // 把 toolCallId、toolName、arguments 传给前端
        }
        return ApiReply.completed(res.text());
    } finally {
        sessions.evictIfIdle(sessionId); // 检查点已落库，安全释放当前 Pod 内存缓存
    }
}

// 3. 接口二：用户在任意时间点击“批准”或“驳回”，请求可打到集群内任意一台 Pod
public ApiReply submitDecision(
        SessionManager sessions, String sessionId, String toolCallId, boolean approved, String denyReason) {
    AgentSession session = sessions.open(sessionId);
    try {
        Approval.Decision decision = approved
                ? Approval.Decision.approved() // 也支持修改参数后放行：Approval.Decision.approvedWithArguments(editedArgs)
                : Approval.Decision.denied(denyReason); // 若希望驳回后立刻终止整轮对话，用 deniedAndTerminate(denyReason)

        AgentResponse res = session.resume(new AgentSession.ResumeInput(
                        List.of(), // 可选：回填由前端/客户端代为执行完毕的外部 ToolResult
                        Map.of(toolCallId, decision)))
                .complete();

        if (res.isSuspended()) {
            // 若模型下一步又触发了另一个需审批工具，继续返回新的审批卡片
            return ApiReply.suspended(session.pendingExecution().orElseThrow().toolCalls());
        }
        return ApiReply.completed(res.text());
    } finally {
        sessions.evictIfIdle(sessionId);
    }
}
```

### 进程异常崩溃后的断点续跑（`PendingPhase.INTERRUPTED`）

如果某台 Pod 在调用大模型或执行工具途中突然 OOM / 重启：
* 处于 `SUSPENDED` 或 `INTERRUPTED` 未完结状态的会话如果直接调用 `session.run(...)`，会立刻抛 `JiException(SESSION)` 保护现场不被写脏。
* 调用方只需检查 `session.pendingExecution()`：
  * `phase() == PendingPhase.SUSPENDED`：等待用户提交审批，调用带参 `session.resume(new AgentSession.ResumeInput(...))`；
  * `phase() == PendingPhase.INTERRUPTED`：直接调用无参 `session.resume().complete()` 自动续跑未配对的工具调用（**at-least-once 至少一次语义**，建议写操作工具做好业务幂等键防护）。

---

## 3. 模式 A：单进程实时审批（`SignalBus`）

对于桌面应用、CLI 或单节点 WebSocket 实时弹窗（几秒内用户在页面点确认）：

```java
import java.time.Duration;
import io.github.bubbletea007.ji.middleware.SignalBus;

SignalBus bus = new SignalBus();

Approval liveApproval = Approval.builder(
                bus.approvalHandler(
                        req -> pushToWebSocket(req.requestId(), req.toolName(), req.arguments()),
                        Duration.ofMinutes(3)))
        .forDestructive()
        .build();

// WebSocket 收到前端传回的确认消息后唤醒等待中的虚拟线程：
bus.decideApproval(requestId, Approval.Decision.approved());
```

---

**← 上一篇：** [自定义数据库 / Redis 会话存储 (`SessionStore`)](custom-session-store.zh-CN.md) · **下一篇 →** [运行护栏、预算控制与无损上下文压缩](guardrails-and-compaction.zh-CN.md)
