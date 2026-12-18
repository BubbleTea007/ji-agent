# 纯 Java 21 快速上手（5 分钟）

[English](quickstart-java.md) | **简体中文** | [返回文档中心](../README.zh-CN.md)

本指南带你从零在一个标准 Maven 或 Gradle 项目中引入 `ji-agent-core`，先用 30 秒在**零 API Key** 下跑通工具调用闭环，再平滑切换到真实大模型流式输出、结构化 `record` 返回与多轮对话。

---

## 1. 环境准备与构建配置

* **JDK 版本**：Java 21+

### Maven (`pom.xml`)

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.bubbletea007</groupId>
      <artifactId>ji-bom</artifactId>
      <version>0.5.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-agent-core</artifactId>
  </dependency>

  <!-- 可选：测试与离线体验用的 MockChatModel 与评估套件 -->
  <dependency>
    <groupId>io.github.bubbletea007</groupId>
    <artifactId>ji-eval</artifactId>
    <scope>test</scope>
  </dependency>
</dependencies>

<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-compiler-plugin</artifactId>
      <version>3.14.0</version>
      <configuration>
        <release>21</release>
        <!-- 使用 @Tool 注解必配：保留方法参数名供 JSON Schema 生成 -->
        <parameters>true</parameters>
      </configuration>
    </plugin>
  </plugins>
</build>
```

### Gradle (`build.gradle.kts`)

```kotlin
dependencies {
    implementation(platform("io.github.bubbletea007:ji-bom:0.5.0"))
    implementation("io.github.bubbletea007:ji-agent-core")
    testImplementation("io.github.bubbletea007:ji-eval")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.compilerArgs.add("-parameters") // 使用 @Tool 注解必配
}
```

> **避坑提示（为什么需要 `-parameters`？）**  
> `@Tool` 通过 Java 反射读取方法参数名。如果忘记加 `-parameters`，Java 字节码里只有 `arg0`、`arg1`——`ji-agent` 会在启动绑定时**直接抛 `JiException(INVALID_CONFIG)` 快速报错**，绝不让错误的 Schema 静默上生产。（注：Spring Boot 项目已自动开启 `-parameters`；若使用编程式 `AgentTool.of(..., MyRecord.class, ...)`，Java `record` 组件名天然保留，无需 `-parameters`。）

---

## 2. 零 API Key：30 秒本地跑通完整闭环

手头暂时没有大模型 API Key？可以直接用 `ji-eval` 里的 `MockChatModel`（或在本仓库执行 `./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample`）体验完整的“模型推理 → 工具调用 → 最终回复”循环：

```java
import java.util.Map;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.eval.MockChatModel;

public final class OfflineDemo {
    public static final class WeatherTools {
        @Tool(value = "查询指定城市的实时天气", readOnly = true)
        public String getWeather(@Description("城市名，如 上海") String city) {
            return city + "：22°C，晴";
        }
    }

    public static void main(String[] args) {
        MockChatModel mock = MockChatModel.create()
                .enqueueToolCall("call_1", "getWeather", Map.of("city", "上海"))
                .enqueueText("上海当前天气晴朗，气温 22°C。");

        Agent agent = Agent.builder(mock)
                .systemPrompt("你是一个贴心的出行助手。")
                .toolsFrom(new WeatherTools())
                .build();

        AgentResponse res = agent.stream("今天上海天气怎么样？")
                .onToolCall(tc -> System.out.println("[调用工具] " + tc.name() + " " + tc.arguments()))
                .onText(System.out::print)
                .complete();
        System.out.printf("%n[执行轮次=%d]%n", res.turns());
    }
}
```

---

## 3. 切换真实大模型（DeepSeek / 通义千问 / OpenAI / Claude / Gemini）

只需把 `MockChatModel` 换成 `Models` 工厂创建的任意模型即可，业务代码一行不用改：

```java
import java.time.Duration;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;

// 任选一种接入：
// 1) DeepSeek / 阿里云百炼(qwen3.8-max) / 智谱(glm-5.3) / 本地 Ollama(qwen3.8:27b) 等兼容端点
ChatModel deepseek = Models.compatible("deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .build();

// 2) OpenAI / Anthropic / Google Gemini 官方端点（自动读取对应环境变量）
ChatModel openai = Models.openai("gpt-6.2-sol").build();           // 读取 OPENAI_API_KEY
ChatModel claude = Models.anthropic("claude-sonnet-5-5").build();  // 读取 ANTHROPIC_API_KEY
ChatModel gemini = Models.gemini("gemini-4-neon").build();         // 读取 GEMINI_API_KEY

Agent agent = Agent.builder(deepseek)
        .systemPrompt("你是一个严谨的 Java 21 助手。")
        .toolsFrom(new OfflineDemo.WeatherTools())
        .maxTurns(10)                        // 最大工具循环轮次护栏
        .runTimeout(Duration.ofSeconds(30))  // 单次请求总超时护栏
        .build();

agent.stream("查一下上海的天气，并给出穿衣建议。")
        .onThinking(chunk -> System.out.print(chunk))
        .onText(System.out::print)
        .complete();
```

> 更多国内模型（百炼通义千问、智谱 GLM、Kimi、火山方舟、本地 Ollama）与重试降级配置，见 **[模型厂商接入速查](../guides/model-providers.zh-CN.md)**。

---

## 4. 获取类型安全的结构化输出 (`record`)

需要模型直接返回强类型 Java 对象入库或做逻辑判断？直接把 `Class<T>`（复杂泛型用 `new TypeToken<List<T>>() {}`）传给 `agent.run(...)`：

```java
@Description("SQL 安全审查结论")
public record ReviewVerdict(
        boolean approved,
        @Description("一句话审查摘要") String summary,
        java.util.List<String> risks) {}

ReviewVerdict verdict = agent.run(
                "请审查这段 SQL：SELECT * FROM orders WHERE id = '" + userInput + "'",
                ReviewVerdict.class)
        .value();

System.out.println("是否通过：" + verdict.approved() + " | 风险项：" + verdict.risks());
```

---

## 5. 3 行代码开启多轮对话记忆

`Agent` 是**不可变、线程安全**的蓝图（在服务端应作为全局单例复用）。需要多轮上下文记忆时，开启一个 `AgentSession`：

```java
import io.github.bubbletea007.ji.core.AgentSession;

try (AgentSession session = agent.newSession()) {
    session.run("我们的订单服务使用了 Java 21 虚拟线程和 PostgreSQL。");
    String followUp = session.run("4 核机器建议把 HikariCP 连接池设多大？").text();
    System.out.println(followUp);
}
```

---

**下一步阅读推荐：**
* 使用 Spring Boot 开发后端接口？ → **[Spring Boot 4 Web 快速上手](quickstart-spring-boot.zh-CN.md)**（或 **[Spring Boot 3.x 无冲突接入](spring-boot-3-and-others.zh-CN.md)**）
* 想搞清多轮持久化会话与 `RunContext` 身份透传？ → **[会话模型与可信上下文](../concepts/sessions-and-context.zh-CN.md)**
