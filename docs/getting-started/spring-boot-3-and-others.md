# Spring Boot 3.x, Quarkus & Manual `@Bean` Wiring

**English** | [简体中文](spring-boot-3-and-others.zh-CN.md) | [Docs Home](../README.md)

While `ji-spring-boot-starter` targets **Spring Boot 4.2+**, **`ji-agent-core` and all other modules (`ji-workspace`, `ji-session-jsonl`, `ji-skills`, `ji-agent`, `ji-codemode`, `ji-mcp`, `ji-acp`, `ji-eval`) run on any Java 21+ framework** — including **Spring Boot 3.x**, **Quarkus**, **Micronaut**, **Vert.x**, or plain Java.

---

## Why Jackson 3 Does Not Conflict with Spring Boot 3.x (Jackson 2)

A common concern when adding modern libraries to a Spring Boot 3.x codebase is Jackson version conflicts.

`ji-agent-core` depends only on **Jackson 3** (`tools.jackson.core:jackson-databind:3.x`):
* Jackson 3 relocated its Java package namespace from `com.fasterxml.jackson.databind.*` to **`tools.jackson.databind.*`** specifically so Jackson 2 and Jackson 3 can run **side-by-side in the same JVM and ClassLoader** with zero conflicts.
* `ji-agent` never leaks any Jackson types in its public API, so your Spring Boot 3.x controllers and services continue using Spring's managed Jackson 2 `ObjectMapper` untouched.

---

## 1. Add `ji-agent-core` to Spring Boot 3.x

Do **not** add `ji-spring-boot-starter` in a Spring Boot 3.x project. Add `ji-agent-core` (and any optional module such as `ji-workspace`, `ji-session-jsonl`, `ji-skills`, `ji-mcp`, or the `ji-agent` umbrella) directly:

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

---

## 2. Wire `ChatModel`, `Agent` & `SessionManager` in 20 Lines

Create a single `@Configuration` class in your Spring Boot 3.x application:

```java
package com.example.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

@Configuration
public class JiAgentConfig {

    @Bean
    public ChatModel chatModel(
            @Value("${llm.base-url:https://api.deepseek.com/v1}") String baseUrl,
            @Value("${llm.api-key}") String apiKey,
            @Value("${llm.model:deepseek-v4-pro}") String model) {
        return Models.compatible("deepseek", baseUrl, model)
                .apiKey(apiKey)
                .build()
                .withRetry(2);
    }

    @Bean
    public Agent supportAgent(
            ChatModel chatModel,
            OrderToolService orderTools, // Your @Service containing @Tool methods
            AsyncTaskExecutor applicationTaskExecutor) {
        return Agent.builder(chatModel)
                .systemPrompt("You are an order support assistant.")
                .toolsFrom(orderTools) // Resolves @Tool even through Spring CGLIB/JDK AOP proxies!
                .executor(applicationTaskExecutor) // Optional: preserves Spring MDC / tracing decorators
                .maxTurns(20)
                .runTimeout(Duration.ofSeconds(60))
                .build();
    }

    @Bean(destroyMethod = "close")
    public SessionManager sessionManager(Agent supportAgent, SessionStore sessionStore) {
        return SessionManager.builder(supportAgent, sessionStore)
                .maxActiveSessions(500)
                .build();
    }
}
```

### Key Details Already Handled for You

1. **Spring AOP Proxy Compatibility**: `Agent.Builder.toolsFrom(...)` automatically inspects parent classes and interfaces behind Spring `@Transactional` / AOP CGLIB and JDK dynamic proxies, invoking `@Tool` methods through the proxy bean so transactions and security aspects fire normally.
2. **MDC & Trace Propagation**: Passing Spring's `applicationTaskExecutor` (configured with your `TaskDecorator` or virtual threads) to `.executor(...)` ensures parallel tool calls and `.completeAsync()` propagate SLF4J MDC and tracing contexts. For business identity (`userId`, `tenantId`), prefer [`RunContext`](../concepts/sessions-and-context.md).
3. **Graceful Shutdown**: `SessionManager` implements `AutoCloseable`, so `@Bean(destroyMethod = "close")` (which Spring also infers automatically) cleanly closes active sessions on container shutdown.

---

**← Previous:** [Spring Boot 4 Web Quickstart](quickstart-spring-boot.md) · **Next →** [Architecture, Modules & Lifecycle](../concepts/architecture-and-modules.md)
