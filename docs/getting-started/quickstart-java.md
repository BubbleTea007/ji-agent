# Pure Java 21 Quickstart (5 Minutes)

**English** | [简体中文](quickstart-java.zh-CN.md) | [Docs Home](../README.md)

In this guide you will set up `ji-agent-core` in a standard Maven or Gradle project, run an offline agent in 30 seconds without an API key, connect a live LLM with streaming and custom tools, and parse type-safe structured outputs.

---

## 1. Prerequisites & Build Configuration

* **JDK 21+**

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

  <!-- Optional: MockChatModel & deterministic evaluation for offline testing -->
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
        <!-- Required when using @Tool methods so Java retains parameter names -->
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
    options.compilerArgs.add("-parameters") // Required for @Tool parameter names
}
```

> **Why `-parameters`?** Declarative `@Tool` methods read parameter names via `Parameter#getName()`. If `-parameters` is missing, `ji-agent` fails fast at startup with `JiException(INVALID_CONFIG)` instead of silently sending `arg0`, `arg1` to the LLM. (If you use programmatic `AgentTool.of(..., MyRecord.class, ...)`, Java `record` component names are always preserved even without `-parameters`.)

---

## 2. Run Offline in 30 Seconds (Zero API Key)

Don't have an API key handy yet? Use `MockChatModel` from `ji-eval` (or run `./mvnw -pl examples -am test-compile exec:java -Dexec.mainClass=io.github.bubbletea007.ji.examples.QuickstartOfflineExample` in this repo) to see the full tool-calling loop immediately:

```java
import java.util.Map;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.eval.MockChatModel;

public final class OfflineDemo {
    public static final class WeatherTools {
        @Tool(value = "Get current weather for a city", readOnly = true)
        public String getWeather(@Description("City name") String city) {
            return city + ": 22°C, Sunny";
        }
    }

    public static void main(String[] args) {
        MockChatModel mock = MockChatModel.create()
                .enqueueToolCall("call_1", "getWeather", Map.of("city", "Shanghai"))
                .enqueueText("It is currently 22°C and sunny in Shanghai.");

        Agent agent = Agent.builder(mock)
                .systemPrompt("You are a helpful assistant.")
                .toolsFrom(new WeatherTools())
                .build();

        AgentResponse res = agent.stream("What's the weather in Shanghai?")
                .onToolCall(tc -> System.out.println("[tool] " + tc.name() + " " + tc.arguments()))
                .onText(System.out::print)
                .complete();
        System.out.printf("%n[turns=%d]%n", res.turns());
    }
}
```

---

## 3. Connect a Live LLM & Stream Responses

Replace `MockChatModel` with any built-in HTTP/2 SSE provider:

```java
import java.time.Duration;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;

// Pick one:
ChatModel openai = Models.openai("gpt-6.2-sol").build();                // reads OPENAI_API_KEY
ChatModel claude = Models.anthropic("claude-sonnet-5-5").build();       // reads ANTHROPIC_API_KEY
ChatModel gemini = Models.gemini("gemini-4-neon").build();              // reads GEMINI_API_KEY
ChatModel deepseek = Models.compatible(                                 // any OpenAI-compatible endpoint
                "deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro")
        .apiKey(System.getenv("DEEPSEEK_API_KEY"))
        .build();

Agent agent = Agent.builder(openai)
        .systemPrompt("You are a concise Java 21 assistant.")
        .toolsFrom(new OfflineDemo.WeatherTools())
        .maxTurns(10)
        .runTimeout(Duration.ofSeconds(30))
        .build();

agent.stream("Check the weather in Tokyo and suggest what to wear.")
        .onThinking(chunk -> System.out.print(chunk))
        .onText(System.out::print)
        .complete();
```

---

## 4. Type-Safe Structured Output

Need a Java `record` back instead of free-form text? Pass the `Class<T>` (or `new TypeToken<List<T>>() {}` for generics) directly to `agent.run(...)`:

```java
@Description("Structured code review verdict")
public record ReviewVerdict(
        boolean approved,
        @Description("One-sentence summary") String summary,
        java.util.List<String> risks) {}

ReviewVerdict verdict = agent.run(
                "Review this SQL: SELECT * FROM orders WHERE id = '" + userInput + "'",
                ReviewVerdict.class)
        .value();

System.out.println("Approved? " + verdict.approved() + " | Risks: " + verdict.risks());
```

---

## 5. Multi-Turn Conversation in 3 Lines

`Agent` is an immutable, thread-safe blueprint (keep it as a singleton). For multi-turn memory, open an `AgentSession`:

```java
import io.github.bubbletea007.ji.core.AgentSession;

try (AgentSession session = agent.newSession()) {
    session.run("My service uses Java 21 virtual threads and PostgreSQL.");
    String followUp = session.run("Recommend a connection pool size for 4 vCPUs.").text();
    System.out.println(followUp);
}
```

---

**Next Steps:**
* Building a Spring service? → **[Spring Boot 4 Web Quickstart](quickstart-spring-boot.md)** (or **[Spring Boot 3.x Wiring](spring-boot-3-and-others.md)**)
* Ready to understand sessions, `RunContext`, and durable storage? → **[Sessions & Trusted Context](../concepts/sessions-and-context.md)**
