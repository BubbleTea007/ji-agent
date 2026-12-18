# Tools & Progressive Discovery (`@Tool`, `ToolSearch`, `Skills`, `CodeMode`)

**English** | [简体中文](tools-and-discovery.zh-CN.md) | [Docs Home](../README.md)

Exposing 5 tools directly to an LLM works great; exposing 150 tools and 30 runbooks directly in the system prompt blows up token costs, breaks prompt KV-caching, and degrades tool-selection accuracy. `ji-agent` provides five progressive layers so your context stays small and cache-friendly at any scale.

---

## 1. Decision Matrix: Which Tool Pattern Should I Choose?

| Scale / Problem | Recommended Primitive | Module | How It Protects Context & KV-Cache |
|---|---|---|---|
| **1–25 domain tools** in a Java/Spring service | **`@Tool`** or **`AgentTool.of(...)`** | `ji-agent-core` | Direct JSON Schema declarations sorted canonically so prompt prefixes never thrash KV-cache |
| **30–500+ tools** (large enterprise API catalog or multiple MCP servers) | **`ToolSearch`** (`AgentPlugin`) | `ji-agent-core` | Marks tools `Exposure.DEFERRED` and exposes only `search_tools` (zero-dep BM25) + `invoke_tool` |
| **Domain SOPs, runbooks & reference docs** (`SKILL.md` standard) | **`Skills`** (`AgentPlugin`) | `ji-agent-core` (+ `SkillSources` in `ji-agent` / `ji.skills` in Spring) | 3-tier disclosure: compact XML catalog (or BM25 `search_skills`) → on-demand `activate_skill` → confined `read_skill_resource` |
| **Multi-step loops, joins, or filtering** across many tool calls in one turn | **`CodeMode`** (`AgentPlugin`) | `ji-codemode` | LLM writes one ES2024 script using `Promise.all`; raw intermediate payloads stay inside GraalJS instead of entering prompt history |
| **Zero-reflection / GraalVM AOT strict mode** | **`AgentTool.of(name, desc, schema, decoder, fn)`** or **`AgentTool.ofMap(...)`** | `ji-agent-core` | Explicit `Schema` builder with zero `java.lang.reflect` usage |

---

## 2. Declarative `@Tool` vs. Programmatic `AgentTool`

### Option A: `@Tool` Methods (Fastest for Business Services)

Supports primitives, enums, `Optional<T>`, `List<T>`, `Map<String, T>`, nested Java `record`s, plus automatic injection of `RunContext` and `AgentTool.Context` (requires `-parameters` compiler flag; enabled by default in Spring Boot):

```java
public final class BillingTools {
    @Tool(
            value = "Issue a refund for a verified duplicate charge",
            destructive = true, // Triggers serial barrier & Approval.forDestructive()
            promptGuidelines = {"Always call lookup_order before refunding"})
    public String refundOrder(
            @Description("Order ID") String orderId,
            @Description("Refund reason") Optional<String> reason,
            RunContext runCtx,
            AgentTool.Context toolCtx) {
        toolCtx.cancellation().throwIfCancelled();
        toolCtx.emitProgress(ToolResult.text("Submitting refund for " + orderId));
        return "Refunded " + orderId + " (" + reason.orElse("duplicate") + ")";
    }
}
```

### Option B: Programmatic `AgentTool.of(...)` (Functional & Zero `-parameters` Requirement)

```java
record LookupInput(@Description("Order ID") String orderId) {}

AgentTool<LookupInput> lookup = AgentTool.of(
                "lookup_order",
                "Look up order details",
                LookupInput.class,
                (in, ctx) -> ToolResult.text("Order " + in.orderId() + ": $49.00"))
        .readOnly();
```

---

## 3. Scaling to 100+ Tools with `ToolSearch`

Wrap large toolsets (such as aggregated MCP tools) in `ToolSearch` so the LLM prompt always carries just **two fixed tool declarations** (`search_tools` and `invoke_tool`):

```java
import io.github.bubbletea007.ji.middleware.ToolSearch;

Agent agent = Agent.builder(model)
        .plugin(ToolSearch.of(hundredsOfTools))
        .build();
```

---

## 4. Agent Skills (`SKILL.md` Progressive Disclosure)

`Skills` implements the open [`agentskills.io`](https://agentskills.io) `SKILL.md` format without mutating the static system prompt mid-conversation (preserving 100% LLM prefix cache hits):

* **L1 (Catalog)**: Injects compact `<available_skills>` metadata (name + description) once into the static system prompt, or switches automatically to BM25 `search_skills` when skills exceed `searchThreshold`.
* **L2 (Instructions)**: The model calls `activate_skill` only when a task matches, loading the full `SKILL.md` body as a tool result.
* **L3 (Bundled Files)**: Exposes path-confined `read_skill_resource` only when reference files exist inside the skill directory.

```java
import java.nio.file.Path;
import io.github.bubbletea007.ji.agent.SkillSources;
import io.github.bubbletea007.ji.middleware.Skills;

Skills skills = Skills.builder()
        .source(SkillSources.workspace(Path.of(".")))     // Scans .agents/skills/*/SKILL.md
        .source(SkillSources.classpath("bundled-skills")) // Loads from JAR resources
        .enableSlashCommands()                            // Expands /skill:<name> in user prompts
        .searchThreshold(25)                              // >25 skills switches L1 to BM25 search
        .build();

Agent agent = Agent.builder(model).plugin(skills).build();
```

---

## 5. Programmatic Orchestration with `CodeMode` (`ji-codemode`)

When a task requires reading 10 logs/APIs and filtering only error lines, classic tool calling takes 10 turns and dumps megabytes of raw JSON into the LLM window. `CodeMode` moves that data-plane work into a locked-down ES2024 GraalJS sandbox (`HostAccess.NONE`, `IOAccess.NONE`, statement/timeout/output quotas):

```java
import io.github.bubbletea007.ji.codemode.CodeMode;
import io.github.bubbletea007.ji.codemode.CodeSandbox;

try (CodeSandbox sandbox = CodeSandbox.builder()
        .timeout(Duration.ofSeconds(20))
        .maxToolCalls(32)
        .maxConcurrentToolCalls(8)
        .build()) {

    CodeMode codeMode = CodeMode.builder()
            .tools(myReadTools) // Wrapped as DEFERRED; rendered as compact TypeScript signatures
            .sandbox(sandbox)
            .build();

    Agent agent = Agent.builder(model).plugin(codeMode).build();
    agent.run("Scan all 8 microservice logs concurrently and list only OOMKilled incidents.");
}
```

Every tool call inside the script (`await Promise.all(...)`) still routes through `AgentTool.Context.callTool(...)`, enforcing all Java `AgentInterceptor`s, `Approval` policies, `CancellationToken`s, and metrics!

---

**← Previous:** [Sessions & Trusted `RunContext`](sessions-and-context.md) · **Next →** [Multi-Agent Collaboration Patterns](multi-agent-patterns.md)
