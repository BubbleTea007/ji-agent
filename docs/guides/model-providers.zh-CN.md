# 大模型厂商接入、企业网关与容错路由

[English](model-providers.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

`Models`（`ji.ai`）直接基于 JDK 21 原生 `HttpClient` HTTP/2 SSE 实现流式协议通信，不依赖任何厂商 SDK、OkHttp 或 Reactor。

---

## 1. 国内外主流大模型一键接入速查表

| 模型厂商 | Java 构建代码 | 最新主力 / 轻量模型 ID（2026.12） | 关键说明 |
|---|---|---|---|
| **DeepSeek** | `Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")` | `deepseek-v4-pro`（旗舰推理）<br/>`deepseek-flash`（V4.1-Flash 极速编码） | 显式传 `.apiKey(...)`；开 `.reasoning(true)` 自动原样回放多轮思考块 |
| **阿里云百炼（通义千问 Qwen）** | `Models.compatible("qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.8-max")` | `qwen3.8-max`（1M 旗舰）<br/>`qwen3.7-plus`（主力）· `qwen3.8-flash`（轻量） | 显式传 `.apiKey(...)`；标准 OpenAI Chat Completions 兼容协议 |
| **智谱 GLM** | `Models.compatible("zhipu", "https://open.bigmodel.cn/api/paas/v4", "glm-5.3")` | `glm-5.3` / `glm-5`（旗舰 Agent MoE）<br/>`glm-5-turbo`（高吞吐） | 国内用 `open.bigmodel.cn`，海外节点可用 `https://api.z.ai/api/paas/v4` |
| **月之暗面 Kimi** | `Models.compatible("kimi", "https://api.moonshot.cn/v1", "kimi-k3.1-pro")` | `kimi-k3.1-pro`（1M 旗舰）<br/>`kimi-k3.1-pro-highspeed` · `kimi-k2.5`（多模态） | 显式传 `.apiKey(...)`；旧版 `moonshot-v1-*` 已退役 |
| **火山方舟（豆包 Seed）** | `Models.compatible("ark", "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-2.1-pro")` | `doubao-seed-2.1-pro`<br/>（或控制台推理接入点 `ep-xxxx`） | 显式传 `.apiKey(...)`；支持模型名直调或接入点 ID |
| **OpenAI 官方** | `Models.openai("gpt-6.2-sol")` | `gpt-6.3-astra`（1M 旗舰）<br/>`gpt-6.2-sol`（均衡主力）· `gpt-6-luna`（轻量） | 自动读 `OPENAI_API_KEY`；官方域名默认走 `ApiMode.RESPONSES` |
| **Anthropic 官方** | `Models.anthropic("claude-sonnet-5-5")` | `claude-opus-5-5` / `claude-fable-5-2`（旗舰）<br/>`claude-sonnet-5-5` · `claude-haiku-5-5` | 自动读 `ANTHROPIC_API_KEY`；默认启用顶层自动 Prompt Caching |
| **Google Gemini 官方** | `Models.gemini("gemini-4-neon")` | `gemini-4-carbon` / `gemini-4-neon`（旗舰推理）<br/>`gemini-4-hydrogen`（极速 Agent） | 自动读 `GEMINI_API_KEY`；原生支持 `thinkingLevel` 与 `thoughtSignature` |
| **OpenRouter** | `Models.compatible("openrouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-5-5")` | `anthropic/claude-sonnet-5-5`<br/>`openai/gpt-6.3-astra` | 显式传 `.apiKey(...)`；可通过 `.header(...)` 附加归因请求头 |
| **本地 Ollama / vLLM** | `Models.compatible("ollama", "http://localhost:11434/v1", "qwen3.8:27b").apiKey("ollama")` | `qwen3.8:27b` · `qwen3-coder:30b`<br/>`glm-5.3-flash` · `deepseek-v4.1-flash` | 传任意非空占位符 Key；适合内网离线部署与本地零成本调试 |

> **安全防呆机制**：`Models.compatible(...)` **绝不会**隐式回退读取 `OPENAI_API_KEY`，防止填错第三方 `baseUrl` 时把你的 OpenAI 密钥误发给外部站点。

---

## 2. 厂商扩展参数 (`extraBody`)、精细超时与多模态（图片 / PDF）

### 自定义顶层 JSON 参数与分阶段超时

```java
import java.time.Duration;
import java.util.Map;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.Timeouts;

ChatModel reasoner = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .reasoning(true)
        .extraBody("thinking", Map.of("type", "enabled")) // 合并到请求 JSON 顶层
        .timeouts(Timeouts.defaults()
                .withTtfb(Duration.ofSeconds(30))  // 首包响应头超时
                .withIdle(Duration.ofSeconds(90))) // SSE 流两个分块之间的最大空闲超时
        .build();
```

### 多模态输入（图片、PDF 与文档自动识别）

`Content` 在 OpenAI、Anthropic、Gemini 三套协议上统一支持字节数组、Base64、`data:` URI 与 URL，并自动通过文件头魔数或扩展名识别 MIME 类型，无需手工指定：

```java
import java.util.List;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;

Message msg = Message.user(List.of(
        Content.text("请核对这份 PDF 发票金额与收据截图是否一致"),
        Content.pdf(invoicePdfBytes, "invoice-2026.pdf"),
        Content.image(receiptPngBytes),
        Content.document(csvBytes, "items.csv")));

String answer = agent.run(List.of(msg)).text();
```

---

## 3. 企业内网 AI 网关：mTLS 证书与动态鉴权头 (`HttpInterceptor`)

### 托管自定义 `HttpClient`（如内网 mTLS 双向证书）

你可以传入应用统一管理的 `HttpClient`（`ji-agent` 不会在内部关闭外部传入的客户端）。**强制安全规则**：自定义 `HttpClient` 必须设置 `HttpClient.Redirect.NEVER`（防止 HTTP 302 重定向把 `Authorization` 头泄漏到外部域名，否则 `build()` 时会立刻抛 `INVALID_CONFIG`）：

```java
import java.net.http.HttpClient;

HttpClient corpClient = HttpClient.newBuilder()
        .sslContext(corporateMtlsSslContext)
        .followRedirects(HttpClient.Redirect.NEVER) // 必配安全约束
        .build();

ChatModel corpModel = Models.compatible("corp-gw", "https://llm-gw.internal.example/v1", "corp-llm")
        .httpClient(corpClient)
        .apiKeySupplier(() -> tokenVault.currentToken()) // 每次请求动态获取最新密钥
        .build();
```

### `HttpInterceptor` 传输层动态改写与审计

```java
import io.github.bubbletea007.ji.ai.HttpInterceptor;

ChatModel traced = Models.compatible("corp-gw", "https://llm-gw.internal.example/v1", "corp-llm")
        .interceptor(HttpInterceptor.beforeRequest(call -> call
                .withHeader("X-Gateway-Auth", issueShortLivedJwt())
                .withBody("trace_id", call.request().sessionId())
                .onResponse((status, headers) -> {/* 记录网关返回的 x-request-id */})))
        .build();
```

---

## 4. 流安全重试、多厂商降级链与动态路由

`withRetry` 与 `withFallback` 均具备**流安全保证**：仅在尚未向下游吐出第一个增量 Token 前执行重试或切备（自动尊重服务端 `Retry-After` 响应头），彻底避免流式输出中途截断重发导致前端出现半截重复文字。

```java
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.RetryPolicy;
import io.github.bubbletea007.ji.core.AgentInterceptor;

// 1. 指数退避重试 + 跨厂商有序主备降级：
ChatModel resilient = primaryDeepSeek
        .withRetry(RetryPolicy.of(2))
        .withFallback(backupQwen, backupOpenAi);

// 2. 在 Agent 内按对话长度、复杂度或 RunContext 动态路由物理模型：
AgentInterceptor router = AgentInterceptor.beforeModel(call ->
        call.request().prompt().messages().size() > 12 ? call.withModel(strongModel) : call);
// 脱离 Agent 直接调用 ji.ai 时，在调用点选模型或直接实现仅 2 个方法的 ChatModel 接口。

// 3. 注册到 ModelRegistry 供持久化 SessionManager 跨重启恢复模型状态：
ModelRegistry registry = ModelRegistry.of(primaryDeepSeek, backupQwen, fastModel);
```

---

**← 上一篇：** [多 Agent 协作模式选型](../concepts/multi-agent-patterns.zh-CN.md) · **下一篇 →** [自定义数据库 / Redis 会话存储 (`SessionStore`)](custom-session-store.zh-CN.md)
