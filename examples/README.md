# ji-agent Examples

- [MinimalAgentExample.java](src/main/java/io/github/bubbletea007/ji/examples/MinimalAgentExample.java) — Minimal pure-Java 21 agent with `Models.openai`, zero-boilerplate `@Tool` binding, and fluent streaming.
- [CompatibleProviderExample.java](src/main/java/io/github/bubbletea007/ji/examples/CompatibleProviderExample.java) — OpenAI-compatible provider (DeepSeek) via `Models.compatible` + `extraBody` + read-only `Workspace` plugin and `SessionManager`.
- [AcpStdioExample.java](src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) — Runnable ACP v1 stdio server exposing a workspace-equipped `ji-agent` to JetBrains IDEs and Zed.
