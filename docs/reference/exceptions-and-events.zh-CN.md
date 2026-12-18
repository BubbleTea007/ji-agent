# 错误码 (`JiException.Code`) 与生命周期事件字典

[English](exceptions-and-events.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

`ji-agent` 所有运行时异常统一收敛为非受检异常 `JiException`，携带强类型枚举 `JiException.Code`、HTTP 状态码（若有）、`retryable()` 可重试标识及 `retryAfter()` 退避建议时长。

---

## 1. `JiException.Code` 11 类错误码与网关处理建议

| `JiException.Code` | 触发原因 | `retryable()` | 后端接口捕获与 HTTP 状态码建议 |
|---|---|---|---|
| `AUTH` | 缺少 API Key 或模型厂商返回 HTTP 401/403 | `false`（可通过 `withFallback` 切备用厂商） | `502 Bad Gateway`（触发运维密钥告警） |
| `PROVIDER` | 模型服务端 HTTP 4xx/5xx、SSE 断流或协议错误 | 429/5xx/网络抖动为 `true`（携带 `retryAfter()`） | `503 Service Unavailable` |
| `TIMEOUT` | 首包 TTFB、SSE 空闲、HTTP 总时长或 `runTimeout` 超时 | 未输出增量前的传输超时为 `true` | `504 Gateway Timeout` |
| `ABORTED` | 被 `CancellationToken` 或 `session.abort()` 主动取消 | `false` | 静默关闭 SSE 连接（前端点“停止”） |
| `BUDGET_EXCEEDED` | 触达 `maxTurns`、`maxTotalTokens` 或 `maxHandoffs` 硬预算 | `false` | `422 Unprocessable Entity` |
| `GUARDRAIL` | 触发 `Interceptors.parallelGuard(...)` 输入风控熔断 | `false` | `400 Bad Request` |
| `INVALID_JSON` | JSON 解析失败或结构化输出不符合目标 Schema | `false` | `502 Bad Gateway` |
| `INVALID_CONFIG` | 构建器参数非法、漏配 `-parameters` 或 `SandboxPolicy` 校验不满足 | `false`（fail-closed） | 启动期直接阻断上线 |
| `TOOL` | 工具入参校验失败、路径越界拦截或工具执行错误 | `false` | `400` / `500` |
| `SESSION` | 对处于 `SUSPENDED`/`INTERRUPTED` 的会话调了 `run()`，或存储读写失败 | `false` | `409 Conflict`（提示调用 `resume` 恢复） |
| `INTERNAL` | 未预期的内部运行时错误 | `false` | `500 Internal Server Error` |

---

## 2. `AgentEvent` 执行生命周期事件（共 12 种，`ji.core`）

可在全局蓝图（`Agent.Builder.onEvent`）、会话（`session.subscribe`）或单次流（`stream(...).onEvent`）上监听。所有监听器均内置**故障隔离**（监听器抛出的异常交由 `Agent.Builder.onError` 处理，绝不影响主流程）：

| 事件类型 | 触发时机 |
|---|---|
| `AgentEvent.AgentStart` | 单次 Run 启动 |
| `AgentEvent.TurnStart` | 进入新一轮“模型推理-工具执行”循环（`turn` 从 1 递增） |
| `AgentEvent.MessageStart` | 模型开始流式返回本轮回复 |
| `AgentEvent.MessageUpdate` | 收到增量 SSE 片段（`text`、`thinking` 或增量工具参数） |
| `AgentEvent.MessageEnd` | 本轮完整 `Message.Assistant` 接收完毕 |
| `AgentEvent.ToolExecutionStart` | 单个工具开始执行（含 `toolCallId` 及嵌套调用时的 `parentToolCallId`） |
| `AgentEvent.ToolExecutionProgress` | 工具内部通过 `ctx.emitProgress(...)` 推送中间进度 |
| `AgentEvent.ToolExecutionEnd` | 工具执行结束（保证每个启动的工具调用**有且仅有一次**结束事件） |
| `AgentEvent.Handoff` | 通过 `Handoff.to(...)` 完成专家控制权移交 |
| `AgentEvent.TurnEnd` | 本轮模型回复与全部工具结果结算完毕 |
| `AgentEvent.AgentEnd` | 整次 Run 正常完成（或因 `Approval.durable()` 干净挂起返回） |
| `AgentEvent.AgentFailed` | 整次 Run 因异常终止 |

> **版本演进兼容建议**：`AgentEvent` 与 `SessionEvent` 均为 `sealed interface`，未来新增事件会以新的子类型加入，编写 `switch` 模式匹配时请保留 `default -> {}` 分支以保证跨小版本二进制平滑升级。

---

## 3. `SessionEvent` 会话管理事件（共 9 种，`ji.session`）

通过 `SessionManager.Builder.onEvent(...)` 监听：

| 事件类型 | 触发时机 |
|---|---|
| `SessionEvent.Started` | 会话在 `SessionManager` 中首次创建或冷加载打开 |
| `SessionEvent.StateChanged` | 会话模型、思考等级、System Prompt、激活工具集或当前活跃专家变更 |
| `SessionEvent.Compacted` / `CompactFailed` | 上下文压缩成功或失败 |
| `SessionEvent.Forked` | 通过 `sessions.fork(...)` 从历史前缀分叉出新会话 |
| `SessionEvent.Renamed` | 会话标题在 `SessionHeader` 中原子更新 |
| `SessionEvent.Reset` | 会话历史清空重置 |
| `SessionEvent.Evicted` | 空闲会话被移出内存缓存（注意：不是 `Closed`，持久化数据完整保留） |
| `SessionEvent.Closed` | 显式调用 `session.close()` 关闭会话 |

---

**← 上一篇：** [Spring Boot `ji.*` 全量配置项参考](spring-properties.zh-CN.md) · **下一篇 →** [安全威胁模型](security-model.zh-CN.md)
