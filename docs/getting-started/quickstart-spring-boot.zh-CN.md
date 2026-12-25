# Spring Boot 4 Web 快速上手（SSE 流式推送与 `@Tool` 自动扫描）

[English](quickstart-spring-boot.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

本指南带你用 `ji-spring-boot-starter` 搭建一个可直接用于生产原型的 **Spring Boot 4** 对话接口，完整覆盖：
1. `application.yml` 声明式接入大模型（DeepSeek / 通义千问 / OpenAI）
2. 在 Spring `@Service` 中编写 `@Tool` 工具，并通过 `RunContext` 安全获取当前登录用户（彻底杜绝大模型伪造 `userId` 和虚拟线程 `ThreadLocal` 丢失问题）
3. 在 `@RestController` 中提供同步 JSON 接口与 **`SseEmitter` 实时流式推送接口**（前端点“停止生成”断开连接时，自动联动取消后端大模型请求）

> **你的项目还在用 Spring Boot 3.x？**  
> 请直接看下一篇 **[Spring Boot 3.x 与手动 `@Bean` 接入指南](spring-boot-3-and-others.zh-CN.md)** —— 只需引入 `ji-agent-core` + 15 行 `@Configuration`，即可零冲突享受完全相同的运行时能力！

---

## 1. 引入依赖 (`pom.xml`)

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.6.1</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webmvc</artifactId>
  </dependency>
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

---

## 2. 配置 `application.yml`

```yaml
spring:
  threads:
    virtual:
      enabled: true

ji:
  models:
    default-model:
      type: openai
      provider: deepseek                    # 若连接 OpenAI 官方，删掉 provider 与 base-url 即可
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro
      max-retries: 2
      primary: true
  agent:
    system-prompt: "你是订单客服助手。回答前请务必先调用工具核实订单状态。"
    max-turns: 15
    run-timeout: 60s
```

启动后，`ji-spring-boot-starter` 会自动为你装配：
* 名为 `default-model` 的 `ChatModel` 与全局 `ModelRegistry`
* 自动扫描所有非 `@Lazy` 单例 Bean 上的 `@Tool` 方法（原生兼容 `@Transactional` / AOP 动态代理）
* 线程安全的不可变单例 `Agent` Bean（如需按请求微调配置，直接调用 `agent.toBuilder()` 派生；若配置了 `SessionStore` Bean 或 `ji.session.dir`，同步装配 `SessionManager`）

---

## 3. 编写业务 `@Tool` 服务（带可信 `RunContext` 身份透传）

**安全铁律**：永远不要把当前登录用户的 `userId` 或 `tenantId` 定义成 `@Tool` 的普通入参让大模型去填！正确做法是定义 `RunContext.Key`，在 `@Tool` 方法参数中直接声明 `RunContext`：

```java
package com.example.support;

import java.util.Objects;
import org.springframework.stereotype.Service;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.Tool;

@Service
public class OrderToolService {

    public static final RunContext.Key<String> USER_ID = RunContext.Key.of("userId");

    @Tool(value = "查询当前登录用户名下的订单物流状态", readOnly = true)
    public String getOrderStatus(
            @Description("订单编号，例如 ORD-1001") String orderId,
            RunContext ctx) {
        String currentUserId = Objects.requireNonNull(ctx.get(USER_ID), "缺少登录用户身份");
        // 严格携带 currentUserId 查询数据库，实现越权防护：
        return "订单 " + orderId + "（归属用户=" + currentUserId + "）：已由顺丰揽收派送中。";
    }
}
```

> **防循环依赖小贴士**：如果声明了 `@Tool` 的 `@Service` 同时又需要注入 `Agent`，请在构造器参数上加 `@Lazy Agent agent`。

---

## 4. 编写同步与 SSE 流式 `@RestController`

```java
package com.example.support;

import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.core.Agent;

@RestController
@RequestMapping("/api/chat")
public class SupportChatController {

    private final Agent agent;

    public SupportChatController(Agent agent) {
        this.agent = agent;
    }

    public record ChatRequest(String message) {}
    public record ChatReply(String reply, int turns, long totalTokens) {}

    /** 1. 同步 JSON 对话接口 */
    @PostMapping
    public ChatReply chat(
            @RequestHeader(value = "X-User-Id", defaultValue = "u_42") String userId,
            @RequestBody ChatRequest req) {
        var res = agent.stream(req.message())
                .context(OrderToolService.USER_ID, userId)
                .complete();
        return new ChatReply(res.text(), res.turns(), res.usage().totalTokens());
    }

    /** 2. SSE 实时流式输出接口（前端断开连接自动中断上游大模型请求） */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestHeader(value = "X-User-Id", defaultValue = "u_42") String userId,
            @RequestParam String message) {
        SseEmitter emitter = new SseEmitter(60_000L);
        CancellationToken cancel = new CancellationToken();

        // 前端关闭页面或超时时，立即取消在途的 LLM HTTP/2 流与工具执行
        emitter.onCompletion(cancel::cancel);
        emitter.onTimeout(cancel::cancel);
        emitter.onError(err -> cancel.cancel());

        agent.stream(message)
                .context(OrderToolService.USER_ID, userId)
                .cancellation(cancel)
                .onToolCall(tc -> sendEvent(emitter, "tool", tc.name()))
                .onText(delta -> sendEvent(emitter, "delta", delta))
                .completeAsync()
                .whenComplete((res, err) -> {
                    if (err != null) {
                        if (!cancel.isCancelled()) {
                            emitter.completeWithError(err);
                        }
                    } else {
                        sendEvent(emitter, "done", String.valueOf(res.usage().totalTokens()));
                        emitter.complete();
                    }
                });

        return emitter;
    }

    private static void sendEvent(SseEmitter emitter, String name, String data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException ignored) {
            // 客户端断开连接，由回调触发 cancel.cancel()
        }
    }
}
```

---

## 5. 用 `curl` 验证流式效果

```bash
curl -N -H "X-User-Id: alice" \
  "http://localhost:8080/api/chat/stream?message=帮我查一下订单%20ORD-1001%20到哪了"
```

输出流示例：

```text
event:tool
data:getOrderStatus

event:delta
data:您的订单 ORD-1001 已由顺丰揽收，正在派送途中。

event:done
data:184
```

---

**下一步阅读推荐：**
* 需要跨 HTTP 请求保存多轮对话历史到数据库？ → **[自定义数据库 / Redis `SessionStore`](../guides/custom-session-store.zh-CN.md)**
* 执行退款/写库前需要弹窗人工审批？ → **[人机协同审批实战](../guides/human-in-the-loop.zh-CN.md)**
* 查看全部 `ji.*` 配置项字典 → **[Spring Boot 全量配置参考](../reference/spring-properties.zh-CN.md)**
