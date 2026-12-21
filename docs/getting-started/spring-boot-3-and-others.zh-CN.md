# Spring Boot 3.x、Quarkus 与手动 `@Bean` 接入指南

[English](spring-boot-3-and-others.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

虽然自动装配模块 `ji-spring-boot-starter` 面向 **Spring Boot 4.2+** 构建，但 **`ji-agent-core` 以及所有功能扩展模块（`ji-workspace`、`ji-session-jsonl`、`ji-skills`、`ji-agent`、`ji-codemode`、`ji-mcp`、`ji-acp`、`ji-eval`）只要求 Java 21+** —— 无论你的存量项目使用 **Spring Boot 3.x**、**Quarkus**、**Micronaut** 还是 **Vert.x**，都可以直接引入并通过 20 行配置无缝运行。

---

## 为什么 Jackson 3 不会与 Spring Boot 3.x 的 Jackson 2 冲突？

许多存量 Spring Boot 3.x 团队担心引入依赖 Jackson 3 的 SDK 会引发类冲突（Jar Hell）。在 `ji-agent` 中完全不存在这个问题：

1. **独立包命名空间**：Jackson 3 官方特意将包名从 `com.fasterxml.jackson.databind.*` 迁移到了 **`tools.jackson.databind.*`**，设计目标正是允许 **Jackson 2 与 Jackson 3 在同一个 JVM 和 ClassLoader 中并存运行**。
2. **公开 API 零泄漏**：`ji-agent` 由 ArchUnit 强制保证公开接口不暴露任何 Jackson 类型，因此你项目原有的 Spring MVC Jackson 2 序列化配置不受任何影响。

---

## 1. 在 Spring Boot 3.x 中引入依赖

注意：Spring Boot 3.x 项目**不要**引入 `ji-spring-boot-starter`，直接引入 `ji-agent-core`（以及按需引入 `ji-workspace`、`ji-session-jsonl`、`ji-skills`、`ji-mcp` 或全家桶 `ji-agent` 等模块）：

```xml
<dependency>
  <groupId>io.github.bubbletea007</groupId>
  <artifactId>ji-agent-core</artifactId>
  <version>0.5.0</version>
</dependency>
```

---

## 2. 用 20 行 `@Configuration` 完成装配

在你的 Spring Boot 3.x 工程中新建一个配置类即可获得与 Starter 完全一致的体验：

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
            OrderToolService orderTools, // 你带有 @Tool 方法的业务 @Service Bean
            AsyncTaskExecutor applicationTaskExecutor) {
        return Agent.builder(chatModel)
                .systemPrompt("你是一个严谨的订单客服助手。")
                .toolsFrom(orderTools) // 原生支持解析 @Transactional 等 Spring CGLIB/JDK AOP 代理 Bean！
                .executor(applicationTaskExecutor) // 可选：接入 Spring 线程池以保留 MDC 日志上下文装饰器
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

### 三个开箱即用的工程细节

1. **AOP 动态代理安全**：`Agent.Builder.toolsFrom(...)` 内置了对 CGLIB 父类与 JDK 接口注解的穿透解析，且反射调用直接作用在 Spring 代理对象上，因此你业务 Bean 上的 `@Transactional`、切面日志与权限校验全部正常生效。
2. **日志 MDC 与链路追踪透传**：把配置了 `TaskDecorator` 或虚拟线程的 `applicationTaskExecutor` 传给 `.executor(...)`，并行工具执行与 `.completeAsync()` 就能保留 SLF4J MDC；业务身份（`userId`、`tenantId`）则推荐统一走 [`RunContext`](../concepts/sessions-and-context.zh-CN.md)。
3. **优雅停机**：`SessionManager` 实现了 `AutoCloseable`，容器停止时会自动关闭所有活跃会话并清理在途任务。

---

**← 上一篇：** [Spring Boot 4 Web 快速上手](quickstart-spring-boot.zh-CN.md) · **下一篇 →** [架构分层、模块选型与执行生命周期](../concepts/architecture-and-modules.zh-CN.md)
