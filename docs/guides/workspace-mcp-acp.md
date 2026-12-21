# Workspace File Tools, MCP Client & IDE ACP Server

**English** | [简体中文](workspace-mcp-acp.zh-CN.md) | [Docs Home](../README.md)

This guide covers three optional modules for connecting `ji-agent` to local filesystems (`ji-workspace`, also bundled in `ji-agent`), external MCP tool servers (`ji-mcp`), and developer IDEs (`ji-acp`).

---

## 1. Confined `Workspace` & Pluggable `CommandRunner` (`ji-workspace`)

`Workspace` (`AgentPlugin`) equips an `Agent` with path-confined file tools, pluggable `CommandRunner` + `SandboxPolicy`, and automatic `AGENTS.md` / `CLAUDE.md` discovery (pair with `ji-session-jsonl` for `JsonlSessionStore` and `ji-skills` for `Skills`, or depend on the `ji-agent` umbrella):

* **Default (`Workspace.of(root)`) is `READ_ONLY` + `confine = true`**: exposes only `read`, `ls`, `find`, and `grep` (honoring `.gitignore` and ReDoS-safe `BoundedRegex`), strictly blocking `..` traversal and symlink escapes.
* **`Workspace.allTools(root)`**: additionally exposes path-confined `write`, `edit` (with unified diff feedback), and `bash`.

```java
import java.nio.file.Path;
import java.util.List;
import io.github.bubbletea007.ji.workspace.SandboxPolicy;
import io.github.bubbletea007.ji.workspace.Workspace;

// Safe default for read-only codebase Q&A and tenant isolation:
Workspace baseWs = Workspace.of(Path.of("/data/workspaces"))
        .withConfine(true)
        .withLoadResources(true);

Workspace tenantWs = baseWs.resolve("tenant-acme"); // Validates path segment against traversal!

// For untrusted code execution, plug in a container/MicroVM CommandRunner + SandboxPolicy:
Workspace sandboxedWs = Workspace.allTools(Path.of("/data/workspaces/job-1"))
        .withCommandRunner(myContainerCommandRunner)
        .withSandboxPolicy(SandboxPolicy.host()
                .withNetwork(SandboxPolicy.NetworkAccess.DENY)
                .withWritableRoots(List.of(Path.of("/data/workspaces/job-1"))));
```

> **Critical security note**: The default `CommandRunner.host()` executes `/bin/sh -c` as the current OS user (with best-effort secret env var scrubbing) — **it is not an OS sandbox**. If `SandboxPolicy` demands `NetworkAccess.DENY` or filesystem roots that the runner does not declare in `capabilities()`, `ji-agent` **fails closed** with `JiException(INVALID_CONFIG)`. Read **[Security & Threat Model](../reference/security-model.md)** before enabling `allTools` in production.

---

## 2. Connecting External MCP Servers (`ji-mcp`)

Add `io.github.bubbletea007:ji-mcp` to connect local `Stdio` or remote `Streamable HTTP` MCP servers. `McpPlugin` supports both stateful `SESSION` and stateless `2026-07-28` (`STATELESS`) protocols (defaulting to `Protocol.AUTO` negotiation):

```java
import io.github.bubbletea007.ji.mcp.McpConnection;
import io.github.bubbletea007.ji.mcp.McpPlugin;

try (McpPlugin mcp = McpPlugin.builder()
        .server(McpConnection.ServerConfig.Stdio.of(
                "fs", "npx", "-y", "@modelcontextprotocol/server-filesystem", "."))
        .server(McpConnection.ServerConfig.Http.withBearerToken(
                        "remote-docs", "https://mcp.example.com/mcp", () -> fetchAccessToken())
                .stateless()) // Optional: force stateless MCP (default is AUTO negotiation)
        .prefixToolNames(true)
        .maxOutputChars(20_000)
        .connect()) {

    Agent agent = Agent.builder(model)
            .plugin(mcp)
            .interceptor(Approval.durable().forDestructive().build())
            .build();

    System.out.println(agent.run("Search the remote docs MCP server for rate limits.").text());
}
```

> **Zero-trust remote annotations**: Remote MCP servers cannot be trusted to self-declare `readOnly=true` to bypass your `Approval.forDestructive()` gate. By default, every MCP tool receives `AgentTool.Annotations.UNTRUSTED` (`readOnly=false`, `destructive=true`). Only call `.withTrustAnnotations(true)` (or `.withAnnotationsMapper(...)`) for first-party servers you control.

---

## 3. Exposing Your Agent to JetBrains IDEs & Zed (`ji-acp`)

Add `io.github.bubbletea007:ji-acp` (zero extra runtime dependencies) to turn any Java `Agent` or `SessionManager` into an **Agent Client Protocol (ACP v1)** stdio server with live thoughts, tool diffs, model switching, `/clear` + custom slash commands, and native IDE permission dialogs:

```java
import io.github.bubbletea007.ji.acp.AcpServer;
import io.github.bubbletea007.ji.core.Approval;

AcpServer.builder(sessionManager)
        .name("ji-agent")
        .title("Internal Java Engineering Agent")
        .modelRegistry(modelRegistry)
        .approval(handler -> Approval.builder(handler).forDestructive().build())
        .command("deploy-check", "Verify deployment readiness", "<service-name>", (ctx, arg) ->
                "Run deployment checklist for service: " + arg)
        .serveStdio();
```

Register in Zed or JetBrains `acp.json`:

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

See runnable examples: [`AcpStdioExample.java`](../../examples/src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) and [`FullStackCodingAgentExample.java`](../../examples/src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java).

---

**← Previous:** [Guardrails, Budgets & Context Compaction](guardrails-and-compaction.md) · **Next →** [Testing, VCR Replay & CI Evaluation](testing-and-eval.md)
