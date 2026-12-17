# ji-agent Examples

- [MinimalAgentExample.java](src/main/java/io/github/bubbletea007/ji/examples/MinimalAgentExample.java) — Minimal pure-Java 21 agent with `Models.openai`, zero-boilerplate `@Tool` binding, and fluent streaming.
- [CompatibleProviderExample.java](src/main/java/io/github/bubbletea007/ji/examples/CompatibleProviderExample.java) — OpenAI-compatible provider (DeepSeek) via `Models.compatible` + `extraBody` + read-only `Workspace` plugin and `SessionManager`.
- [AcpStdioExample.java](src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) — Minimal ACP v1 stdio server exposing a workspace-equipped `ji-agent` to JetBrains IDEs and Zed.
- [FullStackCodingAgentExample.java](src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java) — Full-stack Coding Agent combining `Workspace`, `.agents/skills` (`Skills`), sandboxed `CodeMode`, async Virtual-Thread `Subagents`, `Compactor`, and `AcpServer` (runs either as a JetBrains/Zed ACP server or via `--prompt "..."`).
- [CodeModeEvalBenchmarkExample.java](src/main/java/io/github/bubbletea007/ji/examples/CodeModeEvalBenchmarkExample.java) — Zero-API-key offline `ji-eval` benchmark quantifying turn & context reduction between classic multi-turn tool calling and `ji-codemode`.
