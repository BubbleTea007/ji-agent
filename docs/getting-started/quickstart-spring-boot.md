# Spring Boot 4 Web Quickstart (SSE Streaming & `@Tool` Beans)

**English** | [简体中文](quickstart-spring-boot.zh-CN.md) | [Docs Home](../README.md)

This guide builds a complete, production-shaped **Spring Boot 4** web endpoint using `ji-spring-boot-starter`:
1. Declarative model & agent setup in `application.yml`
2. A Spring `@Service` with `@Tool` methods receiving the authenticated user via `RunContext` (never via LLM arguments or fragile `ThreadLocal`s)
3. A `@RestController` exposing both synchronous JSON and **SSE (`SseEmitter`) live streaming** with automatic upstream cancellation when the browser disconnects

> Still on **Spring Boot 3.x**? Jump to **[Spring Boot 3.x & Manual `@Bean` Wiring](spring-boot-3-and-others.md)** — you get the exact same runtime capabilities in 15 lines of `@Configuration`.

---

## 1. Dependencies (`pom.xml`)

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

*(Note: In Spring Boot 4, `spring-boot-starter-webmvc` or `spring-boot-starter-web` provides Spring MVC + `SseEmitter`.)*

---

## 2. Configure `application.yml`

```yaml
spring:
  threads:
    virtual:
      enabled: true

ji:
  models:
    default-model:
      type: openai
      provider: deepseek                    # Or omit provider/base-url to use official OpenAI
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY}
      model: deepseek-v4-pro
      max-retries: 2
      primary: true
  agent:
    system-prompt: "You are a helpful order support assistant. Always verify order status before answering."
    max-turns: 15
    run-timeout: 60s
```

`ji-spring-boot-starter` automatically registers:
* A `ChatModel` bean named `default-model` and a `ModelRegistry`
* All singleton Spring beans containing `@Tool` methods (compatible with `@Transactional` / AOP CGLIB & JDK proxies)
* A thread-safe immutable singleton `Agent` bean — derive per-request variants via `agent.toBuilder()` (plus `SessionManager` if a `SessionStore` bean or `ji.session.dir` is configured)

---

## 3. Write a `@Tool` Spring Bean with Trusted `RunContext`

Never ask the LLM to pass security-sensitive fields like `userId` or `tenantId` as tool parameters! Define a `RunContext.Key` and let `ji-agent` inject `RunContext` directly into your `@Tool` method:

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

    @Tool(value = "Look up an order belonging to the current user", readOnly = true)
    public String getOrderStatus(
            @Description("Order number, e.g. ORD-1001") String orderId,
            RunContext ctx) {
        String currentUserId = Objects.requireNonNull(ctx.get(USER_ID), "Missing authenticated userId");
        // Query your database scoped strictly to currentUserId:
        return "Order " + orderId + " (owner=" + currentUserId + "): Shipped via SF Express.";
    }
}
```

> **Circular dependency tip**: If a `@Service` declaring `@Tool` methods also needs to inject `Agent`, annotate the injected parameter with `@Lazy Agent agent`.

---

## 4. Expose Synchronous & SSE Streaming Endpoints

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

    /** 1. Simple synchronous JSON endpoint */
    @PostMapping
    public ChatReply chat(
            @RequestHeader(value = "X-User-Id", defaultValue = "u_42") String userId,
            @RequestBody ChatRequest req) {
        var res = agent.stream(req.message())
                .context(OrderToolService.USER_ID, userId)
                .complete();
        return new ChatReply(res.text(), res.turns(), res.usage().totalTokens());
    }

    /** 2. Real-time Server-Sent Events (SSE) streaming with disconnect cancellation */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestHeader(value = "X-User-Id", defaultValue = "u_42") String userId,
            @RequestParam String message) {
        SseEmitter emitter = new SseEmitter(60_000L);
        CancellationToken cancel = new CancellationToken();

        // Abort the upstream LLM HTTP/2 stream & running tools if client disconnects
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
            // Client disconnected; onError/onCompletion triggers CancellationToken
        }
    }
}
```

---

## 5. Test with `curl`

```bash
curl -N -H "X-User-Id: alice" \
  "http://localhost:8080/api/chat/stream?message=Where%20is%20my%20order%20ORD-1001%3F"
```

Expected SSE stream:

```text
event:tool
data:getOrderStatus

event:delta
data:Your order ORD-1001 has been shipped via SF Express.

event:done
data:184
```

---

**Next Steps:**
* Need multi-turn conversation history across HTTP requests? → **[Custom Database / Redis `SessionStore`](../guides/custom-session-store.md)**
* Need human approval before executing refund/write tools? → **[Human-in-the-Loop Approvals](../guides/human-in-the-loop.md)**
* Full list of `ji.*` YAML properties → **[Spring Configuration Reference](../reference/spring-properties.md)**
