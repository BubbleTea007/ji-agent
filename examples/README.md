# Runnable `ji-agent` Examples

Every example below compiles against the workspace modules and can be launched with a single `./mvnw` command from the repository root.

---

## 1. Zero-API-Key Offline Examples (Run Immediately)

No account or environment variable required:

```bash
# 1) 30-second newcomer tour (@Tool + RunContext + streaming + structured output + multi-turn session)
./mvnw -pl examples -am test-compile exec:java

# 2) Stateless multi-pod durable approval (Approval.durable() + custom JSON SessionStore + ResumeInput)
./mvnw -pl examples -am test-compile exec:java \
  -Dexec.mainClass=io.github.bubbletea007.ji.examples.DurableApprovalWorkflowExample

# 3) Offline ji-eval benchmark comparing classic 8-turn tool calling vs. 1-turn sandboxed CodeMode
./mvnw -pl examples -am test-compile exec:java \
  -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample
```

---

## 2. Live LLM & IDE Examples

Set your provider API key before running:

```bash
# 4) Minimal OpenAI streaming agent with @Tool
OPENAI_API_KEY=sk-... ./mvnw -pl examples -am test-compile exec:java \
  -Dexec.mainClass=io.github.bubbletea007.ji.examples.MinimalAgentExample

# 5) OpenAI-compatible provider (DeepSeek) + read-only Workspace + persistent JSONL SessionManager
DEEPSEEK_API_KEY=sk-... ./mvnw -pl examples -am test-compile exec:java \
  -Dexec.mainClass=io.github.bubbletea007.ji.examples.CompatibleProviderExample

# 6) Full-stack Coding Agent (Workspace + Skills + CodeMode + async Subagents + Compactor) via CLI prompt
OPENAI_API_KEY=sk-... ./mvnw -pl examples -am test-compile exec:java \
  -Dexec.mainClass=io.github.bubbletea007.ji.examples.FullStackCodingAgentExample \
  -Dexec.args='--prompt "Summarize the modules in this repository"'
```

---

## 3. Source Index

| File | Demonstrated Capabilities |
|---|---|
| [QuickstartOfflineExample.java](src/main/java/io/github/bubbletea007/ji/examples/QuickstartOfflineExample.java) | Zero-API-key `@Tool`, `RunContext`, streaming, structured `record` output, multi-turn `AgentSession` |
| [DurableApprovalWorkflowExample.java](src/main/java/io/github/bubbletea007/ji/examples/DurableApprovalWorkflowExample.java) | Zero-API-key `Approval.durable()`, custom JSON-row `SessionStore` (`toJson`/`fromJson` + `appendIfLeaf`), multi-pod `ResumeInput` |
| [CodeModeEvalBenchmarkExample.java](src/main/java/io/github/bubbletea007/ji/examples/CodeModeEvalBenchmarkExample.java) | Zero-API-key `ji-eval` + `ji-codemode` (`Promise.all` log filtering context reduction benchmark) |
| [MinimalAgentExample.java](src/main/java/io/github/bubbletea007/ji/examples/MinimalAgentExample.java) | Live `Models.openai`, `@Tool`, streaming, `runTimeout` budget |
| [CompatibleProviderExample.java](src/main/java/io/github/bubbletea007/ji/examples/CompatibleProviderExample.java) | Live `Models.compatible` (DeepSeek), `extraBody`, read-only `Workspace`, `SessionManager` |
| [AcpStdioExample.java](src/main/java/io/github/bubbletea007/ji/examples/AcpStdioExample.java) | Minimal ACP v1 stdio server connecting `ji-agent` to JetBrains IDEs and Zed |
| [FullStackCodingAgentExample.java](src/main/java/io/github/bubbletea007/ji/examples/FullStackCodingAgentExample.java) | Full-stack Coding Agent combining `Workspace`, `Skills`, `CodeMode`, `Subagents`, `Compactor`, and `AcpServer` |
