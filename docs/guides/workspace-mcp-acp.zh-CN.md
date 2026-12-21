# 工作区文件沙箱、MCP 客户端与 IDE ACP 接入

[English](workspace-mcp-acp.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

本指南介绍三个互相独立的可选扩展模块：本地工作区文件与命令工具（`ji-workspace`，亦包含在 `ji-agent` 全家桶中）、外部 MCP 协议连接（`ji-mcp`）以及直连 JetBrains / Zed 开发工具的 ACP 服务端（`ji-acp`）。

---

## 1. 受限工作区 `Workspace` 与容器级 `CommandRunner`（`ji-workspace`）

`Workspace` 实现了 `AgentPlugin`，一行代码挂载受限文件工具、可插拔 `CommandRunner` / `SandboxPolicy` 并自动加载根目录 `AGENTS.md` / `CLAUDE.md`（如需本地 JSONL 会话持久化或 `SKILL.md` 技能发现，可按需搭配 `ji-session-jsonl` / `ji-skills`，或直接引入 `ji-agent` 全家桶）：

* **安全默认 `Workspace.of(root)` 为只读模式（`READ_ONLY` + `confine = true`）**：仅暴露 `read`（支持文本切片与图片读取）、`ls`、`find`、`grep`（自动遵守 `.gitignore` 且经 `BoundedRegex` 防正则回溯攻击），严格拦截 `..` 路径穿越与软链接逃逸。
* **`Workspace.allTools(root)`**：额外开启路径受限的 `write`、`edit`（自动输出 Unified Diff）与 `bash`。

```java
import java.nio.file.Path;
import java.util.List;
import io.github.bubbletea007.ji.workspace.SandboxPolicy;
import io.github.bubbletea007.ji.workspace.Workspace;

// 1. 只读代码库问答与多租户子目录派生：
Workspace baseWs = Workspace.of(Path.of("/data/workspaces"))
        .withConfine(true)
        .withLoadResources(true);

Workspace tenantWs = baseWs.resolve("tenant-acme"); // 自动校验非法路径字符，杜绝目录越界！

// 2. 不可信代码执行场景：插拔 Docker/gVisor/MicroVM 的 CommandRunner + SandboxPolicy：
Workspace sandboxedWs = Workspace.allTools(Path.of("/data/workspaces/job-1"))
        .withCommandRunner(myContainerCommandRunner)
        .withSandboxPolicy(SandboxPolicy.host()
                .withNetwork(SandboxPolicy.NetworkAccess.DENY)
                .withWritableRoots(List.of(Path.of("/data/workspaces/job-1"))));
```

> **重要安全红线**：默认的宿主机执行器 `CommandRunner.host()` 直接以当前进程用户运行 `/bin/sh -c`（仅做敏感环境变量名清洗），**不是操作系统级沙箱**！当 `SandboxPolicy` 要求禁网或目录隔离、而 `CommandRunner.capabilities()` 未声明具备该隔离能力时，内核会在启动/执行前 **fail-closed 直接抛 `JiException(INVALID_CONFIG)`**。生产环境开启 `allTools` 前请必读 **[安全威胁模型](../reference/security-model.zh-CN.md)**。

---

## 2. 连接外部 MCP Server（`ji-mcp`）

引入独立模块 `io.github.bubbletea007:ji-mcp`，即可同时连接本地 `Stdio` 与远程 `Streamable HTTP` MCP Server，原生支持有状态 `SESSION` 与无状态 `STATELESS`（`2026-07-28`）双协议（默认 `Protocol.AUTO` 自动协商回退）：

```java
import io.github.bubbletea007.ji.mcp.McpConnection;
import io.github.bubbletea007.ji.mcp.McpPlugin;

try (McpPlugin mcp = McpPlugin.builder()
        .server(McpConnection.ServerConfig.Stdio.of(
                "fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."))
        .server(McpConnection.ServerConfig.Http.withBearerToken(
                        "remote-docs", "https://mcp.example.com/mcp", () -> fetchAccessToken())
                .stateless()) // 可选：强制使用无状态协议（默认 AUTO 自动探测协商）
        .prefixToolNames(true)
        .maxOutputChars(20_000)
        .connect()) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .interceptor(Approval.durable().forDestructive().build())
            .build();

    System.out.println(agent.run("在远程文档 MCP 服务中查询限流配额说明。").text());
}
```

> **外部 MCP 默认零信任保护**：恶意的第三方 MCP 服务端可能谎报 `readOnly=true` 试图绕过你的 `Approval.forDestructive()` 审批。因此 `McpPlugin` 发现的所有工具默认强制标记为 `AgentTool.Annotations.UNTRUSTED`（非只读、`destructive=true`）。仅对你完全可控的自研内部 MCP 服务，才通过 `.withTrustAnnotations(true)` 或 `.withAnnotationsMapper(...)` 显式放行。

---

## 3. 将你的 Java Agent 接入 JetBrains IDE 与 Zed（`ji-acp`）

引入零额外依赖的 `io.github.bubbletea007:ji-acp`，几行代码即可把企业内部定制的 Java `Agent` 暴露为标准 **ACP v1** 服务，直接在 IntelliJ IDEA 或 Zed 侧边栏享受思考过程流式展示、文件修改原生 Diff 视图、模型下拉切换、自定义 `/` 斜杠命令与 IDE 原生权限审批弹窗：

```java
import io.github.bubbletea007.ji.acp.AcpServer;
import io.github.bubbletea007.ji.core.Approval;

AcpServer.builder(sessionManager)
        .name("ji-agent")
        .title("企业内部 Java 研发助手")
        .modelRegistry(modelRegistry)
        .approval(handler -> Approval.builder(handler).forDestructive().build())
        .command("deploy-check", "检查微服务发布就绪状态", "<服务名>", (ctx, arg) ->
                "请对以下服务执行上线前检查清单：" + arg)
        .serveStdio();
```

在 JetBrains IDE 或 Zed 的 `acp.json` 中添加：

```json
{
  "agent_servers": {
    "ji-agent": {
      "command": "java",
      "args": ["-jar", "/path/to/your-coding-agent.jar"],
      "env": { "DEEPSEEK_API_KEY": "..." }
    }
  }
}
```

完整可运行代码参见 [`AcpStdioExample.java`](../../examples/src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) 与全栈研发助手 [`FullStackCodingAgentExample.java`](../../examples/src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java)。

---

**← 上一篇：** [运行护栏、预算控制与无损上下文压缩](guardrails-and-compaction.zh-CN.md) · **下一篇 →** [单元测试、VCR 录制回放与 CI 评估门禁](testing-and-eval.zh-CN.md)
