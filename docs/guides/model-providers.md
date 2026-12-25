# Model Providers, Enterprise Gateways & Resilient Routing

**English** | [简体中文](model-providers.zh-CN.md) | [Docs Home](../README.md)

`Models` (`ji.ai`) communicates directly with LLM endpoints over JDK 21 `HttpClient` HTTP/2 Server-Sent Events (SSE) — zero vendor SDKs, zero OkHttp, and zero Reactor.

---

## 1. Provider Quick-Copy Cheat Sheet

| Provider | Factory Call | Current Flagship / Fast Model IDs (2026.12) | Notes |
|---|---|---|---|
| **OpenAI** | `Models.openai("gpt-6.2-sol")` | `gpt-6.3-astra` (1M flagship)<br/>`gpt-6.2-sol` (balanced) · `gpt-6-luna` (fast) | Reads `OPENAI_API_KEY`; defaults to `ApiMode.RESPONSES` on `api.openai.com` |
| **Anthropic** | `Models.anthropic("claude-sonnet-5-5")` | `claude-opus-5-5` / `claude-fable-5-2` (flagship)<br/>`claude-sonnet-5-5` · `claude-haiku-5-5` | Reads `ANTHROPIC_API_KEY`; top-level prompt caching enabled by default |
| **Google Gemini** | `Models.gemini("gemini-4-neon")` | `gemini-4-carbon` / `gemini-4-neon` (frontier)<br/>`gemini-4-hydrogen` (fast agentic) | Reads `GEMINI_API_KEY`; native REST SSE (`thinkingLevel`, `thoughtSignature`) |
| **DeepSeek** | `Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")` | `deepseek-v4-pro` (flagship reasoning)<br/>`deepseek-flash` (V4.1-Flash fast coding) | Pass `.apiKey(...)`; preserves `reasoning_content` across tool turns |
| **Alibaba Qwen (DashScope)** | `Models.compatible("qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.8-max")` | `qwen3.8-max` (1M flagship)<br/>`qwen3.7-plus` (balanced) · `qwen3.8-flash` (fast) | Pass `.apiKey(...)`; OpenAI-compatible Chat Completions |
| **Zhipu GLM (Z.ai)** | `Models.compatible("zhipu", "https://open.bigmodel.cn/api/paas/v4", "glm-5.3")` | `glm-5.3` / `glm-5` (flagship MoE)<br/>`glm-5-turbo` (high-throughput) | Or international endpoint `https://api.z.ai/api/paas/v4` |
| **Moonshot Kimi** | `Models.compatible("kimi", "https://api.moonshot.cn/v1", "kimi-k3.1-pro")` | `kimi-k3.1-pro` (1M flagship)<br/>`kimi-k3.1-pro-highspeed` · `kimi-k2.5` (multimodal) | Pass `.apiKey(...)`; legacy `moonshot-v1-*` retired |
| **Volcengine Ark (Doubao Seed)** | `Models.compatible("ark", "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-2.1-pro")` | `doubao-seed-2.1-pro`<br/>(or endpoint ID `ep-xxxx`) | Pass `.apiKey(...)`; OpenAI-compatible Chat Completions |
| **OpenRouter** | `Models.compatible("openrouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-5-5")` | `anthropic/claude-sonnet-5-5`<br/>`openai/gpt-6.3-astra` | Pass `.apiKey(...)`; add attribution headers via `.header(...)` |
| **Local Ollama / vLLM** | `Models.compatible("ollama", "http://localhost:11434/v1", "qwen3.8:27b").apiKey("ollama")` | `qwen3.8:27b` · `qwen3-coder:30b`<br/>`glm-5.3-flash` · `deepseek-v4.1-flash` | Pass any non-blank dummy key; zero-cost local & air-gapped dev |

> **Security rule**: `Models.compatible(...)` deliberately **never** falls back to `OPENAI_API_KEY` so an accidental base URL misconfiguration cannot leak your OpenAI key to a third-party host.

---

## 2. Reasoning Parameters, Timeouts & Multimodal Inputs (Images & PDFs)

### Custom Vendor Fields (`extraBody`) & Granular Timeouts

```java
import java.time.Duration;
import java.util.Map;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.Timeouts;

ChatModel reasoner = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled"))
        .timeouts(Timeouts.defaults()
                .withTtfb(Duration.ofSeconds(30))  // Time-to-first-byte header deadline
                .withIdle(Duration.ofSeconds(90))) // Max silence between SSE chunks
        .build();
```

### Multimodal Messages (`Content.image`, `Content.pdf`, `Content.document`)

`Content` works uniformly across OpenAI (Responses & Chat), Anthropic, and Gemini, auto-detecting MIME types from PNG/JPEG/GIF/WebP/`%PDF-` magic bytes, `data:` URIs, or file extensions:

```java
import java.util.List;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;

Message msg = Message.user(List.of(
        Content.text("Verify whether the invoice total matches the receipt."),
        Content.pdf(invoicePdfBytes, "invoice-2026.pdf"),
        Content.image(receiptPngBytes),
        Content.document(csvBytes, "line-items.csv")));

String answer = agent.run(List.of(msg)).text();
```

---

## 3. Corporate Gateways: mTLS `HttpClient` & Dynamic Auth (`HttpInterceptor`)

### Custom mTLS / Proxy `HttpClient`

You can supply an application-managed `HttpClient` (`ji-agent` never closes caller-owned clients). **Important**: `HttpClient.Redirect.NEVER` is mandatory (`build()` fails fast with `INVALID_CONFIG` otherwise, preventing HTTP 302 redirect credential leaks):

```java
import java.net.http.HttpClient;

HttpClient corpClient = HttpClient.newBuilder()
        .sslContext(corporateMtlsSslContext)
        .followRedirects(HttpClient.Redirect.NEVER) // Mandatory security invariant
        .build();

ChatModel corpModel = Models.compatible("corp-gw", "https://llm-gw.internal.example/v1", "corp-llm")
        .httpClient(corpClient)
        .apiKeySupplier(() -> tokenVault.currentToken()) // Refreshed on every request
        .build();
```

### Transport-Level `HttpInterceptor`

Inject per-request gateway trace fields or inspect raw HTTP headers and SSE frames:

```java
import io.github.bubbletea007.ji.ai.HttpInterceptor;

ChatModel traced = Models.compatible("corp-gw", "https://llm-gw.internal.example/v1", "corp-llm")
        .interceptor(HttpInterceptor.beforeRequest(call -> call
                .withHeader("X-Gateway-Token", issueShortLivedJwt())
                .withBody("trace_id", call.request().sessionId())
                .onResponse((status, headers) -> {/* record upstream request-id */})))
        .build();
```

---

## 4. Stream-Safe Retries, Fallbacks & Dynamic Routing

`withRetry` and `withFallback` are **stream-safe**: they retry or fail over on HTTP 429/5xx/network timeouts **only before the first content delta has been emitted** to the caller, preventing corrupted half-duplicated streams.

```java
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.RetryPolicy;
import io.github.bubbletea007.ji.core.AgentInterceptor;

// 1. Exponential backoff (honoring server Retry-After headers) + ordered multi-vendor failover:
ChatModel resilient = primaryModel
        .withRetry(RetryPolicy.of(2))
        .withFallback(backupClaude, backupGemini);

// 2. Dynamic per-turn or multi-tenant routing inside Agent (with full RunContext access):
AgentInterceptor router = AgentInterceptor.beforeModel(call ->
        call.request().prompt().messages().size() > 12 ? call.withModel(strongModel) : call);
// Outside Agent, pick the ChatModel directly at the call site or wrap the 2-method ChatModel interface.

// 3. Register models so durable SessionManager can restore model selection across restarts:
ModelRegistry registry = ModelRegistry.of(primaryModel, backupClaude, fastModel);
```

---

**← Previous:** [Multi-Agent Collaboration Patterns](../concepts/multi-agent-patterns.md) · **Next →** [Custom Database / Redis `SessionStore`](custom-session-store.md)
