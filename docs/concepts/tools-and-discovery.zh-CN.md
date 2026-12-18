# 工具开发与渐进式发现选型（`@Tool`、`ToolSearch`、`Skills`、`CodeMode`）

[English](tools-and-discovery.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

当你的 Agent 只有 5 个工具时，直接挂在 `Agent` 上最简单；但当企业内部有 200 个微服务接口和 40 份运维 SOP 手册时，全塞进 System Prompt 会瞬间撑爆 Token 成本、击穿前缀 KV-Cache，并导致模型选错工具。`ji-agent` 提供了五层渐进式工具架构。

---

## 1. 一张表选对工具与技能方案

| 你的业务规模 / 痛点 | 推荐方案 | 所属模块 | 如何保护上下文与 KV-Cache |
|---|---|---|---|
| **1～25 个常规业务接口** | **`@Tool`** 或 **`AgentTool.of(...)`** | `ji-agent-core` | JSON Schema 键名强制字典序规范化输出，确保前缀缓存稳定命中 |
| **30～500+ 个海量工具**（内部 API 网关或多个 MCP 服务） | **`ToolSearch`** (`AgentPlugin`) | `ji-agent-core` | 自动将海量工具转为 `DEFERRED` 隐藏，仅向模型暴露固定的 `search_tools`（零依赖支持中文分词的 BM25）与 `invoke_tool` |
| **业务 SOP 手册、规范文档与附属模板**（遵循 `SKILL.md` 标准） | **`Skills`** (`AgentPlugin`) | `ji-agent-core`（磁盘/Classpath 扫描在 `ji-agent` / Spring Starter） | 三层按需披露：L1 紧凑目录（或 BM25 `search_skills`）→ L2 `activate_skill` 按需加载正文 → L3 受限读取附属文件，永不中途篡改 System Prompt |
| **单轮需要循环调十几个接口、并发聚合并过滤中间数据** | **`CodeMode`** (`AgentPlugin`) | `ji-codemode` | 模型生成一段 ES2024 脚本通过 `Promise.all` 并发调用并过滤，海量原始返回留在 GraalJS 沙箱内，仅把最终几行结果回传大模型 |
| **零反射 / 严格动态 Schema 场景** | **`AgentTool.of(..., Schema, ...)`** 或 **`AgentTool.ofMap(...)`** | `ji-agent-core` | 手动构建 `Schema`，完全不使用 `java.lang.reflect` |

---

## 2. 声明式 `@Tool` vs 编程式 `AgentTool`

### 方式 A：`@Tool` 注解绑定（业务服务开发首选）

支持基础类型、枚举、`Optional<T>`、`List<T>`、`Map<String, T>`、嵌套 `record`，并支持在参数中直接注入 `RunContext`（业务上下文）与 `AgentTool.Context`（取消令牌、进度推送、嵌套调用）：

```java
public final class BillingTools {
    @Tool(
            value = "为已核实的重复扣款订单发起退款",
            destructive = true, // 标记为破坏性写操作：自动开启串行屏障，并可被 Approval.forDestructive() 拦截审批
            promptGuidelines = {"调用退款前必须先调用 lookup_order 核实扣款记录"})
    public String refundOrder(
            @Description("订单编号") String orderId,
            @Description("可选退款备注") Optional<String> reason,
            RunContext runCtx,
            AgentTool.Context toolCtx) {
        toolCtx.cancellation().throwIfCancelled();
        toolCtx.emitProgress(ToolResult.text("正在向支付网关提交退款：" + orderId));
        return "订单 " + orderId + " 退款成功（原因：" + reason.orElse("重复扣款") + "）";
    }
}
```

### 方式 B：编程式 `AgentTool.of(...)`（函数式且无需 `-parameters` 编译参数）

```java
record LookupInput(@Description("订单编号") String orderId) {}

AgentTool<LookupInput> lookup = AgentTool.of(
                "lookup_order",
                "查询订单详情",
                LookupInput.class,
                (in, ctx) -> ToolResult.text("订单 " + in.orderId() + "：实付 ¥49.00"))
        .readOnly();
```

---

## 3. 百级工具按需发现：`ToolSearch`

把成百上千个工具交给 `ToolSearch.of(...)`，模型侧始终只看到 `search_tools` 和 `invoke_tool` 两个固定工具：

```java
import io.github.bubbletea007.ji.middleware.ToolSearch;

Agent agent = Agent.builder(model)
        .plugin(ToolSearch.of(hundredsOfTools))
        .build();
```

---

## 4. 业务知识与 SOP 渐进式披露：`Skills` (`SKILL.md`)

`Skills` 原生实现 [`agentskills.io`](https://agentskills.io) 开放标准，分三层按需加载，不污染前缀缓存：
* **L1（目录层）**：在静态系统提示词末尾附带紧凑的 `<available_skills>` 名称与简介；当技能超过 `searchThreshold` 时自动切为 BM25 `search_skills` 搜索工具。
* **L2（正文层）**：命中相关任务时，模型调用只读工具 `activate_skill` 将完整 Markdown SOP 作为工具结果载入。
* **L3（附属资源层）**：仅当技能目录含参考文件时才暴露路径受限的 `read_skill_resource`（防路径穿越、防软链逃逸）。

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.agent.SkillSources;
import io.github.bubbletea007.ji.middleware.Skills;

Skills skills = Skills.builder()
        .source(SkillSources.workspace(Path.of(".")))     // 扫描工作区 .agents/skills/*/SKILL.md
        .source(SkillSources.classpath("bundled-skills")) // 支持扫描 JAR 包内资源（Spring Starter 支持嵌套 Fat-JAR）
        .enableSlashCommands()                            // 支持用户输入 /skill:<name> 显式展开
        .searchThreshold(25)                              // 超过 25 个技能自动启用 BM25 检索
        .build();

Agent agent = Agent.builder(model).plugin(skills).build();
```

---

## 5. 沙箱脚本并发编排：`CodeMode` (`ji-codemode`)

比如“并发读取 8 个微服务的 4KB 日志并找出 ERROR 行”：传统工具调用要往返 8 轮并把 32KB 原始日志全塞进大模型上下文；而开启 `CodeMode` 后，模型只需生成一段 ES2024 脚本在受限 GraalJS 沙箱内 `Promise.all` 并发拉取并过滤，实测可减少 **90%+ 的上下文 Token**（详见离线基准示例 `CodeModeEvalBenchmarkExample`）：

```java
import io.github.bubbletea007.ji.codemode.CodeMode;
import io.github.bubbletea007.ji.codemode.CodeSandbox;

try (CodeSandbox sandbox = CodeSandbox.builder()
        .timeout(Duration.ofSeconds(20))
        .maxToolCalls(32)
        .maxConcurrentToolCalls(8)
        .build()) {

    CodeMode codeMode = CodeMode.builder()
            .tools(myReadTools) // 自动转为 DEFERRED 并渲染紧凑的 TypeScript 类型签名供模型编写脚本
            .sandbox(sandbox)
            .build();

    Agent agent = Agent.builder(model).plugin(codeMode).build();
    agent.run("并发检查全部 8 个微服务的最新日志，只列出发生 OOMKilled 的服务。");
}
```

脚本内的每一次工具调用依然完整经过 Java 侧的 `AgentInterceptor` 拦截器链、`Approval` 审批与 `CancellationToken` 超时取消！

---

**← 上一篇：** [会话模型与可信上下文 (`RunContext`)](sessions-and-context.zh-CN.md) · **下一篇 →** [多 Agent 协作模式选型](multi-agent-patterns.zh-CN.md)
