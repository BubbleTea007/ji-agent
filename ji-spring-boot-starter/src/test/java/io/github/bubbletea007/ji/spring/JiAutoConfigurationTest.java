package io.github.bubbletea007.ji.spring;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.HttpInterceptor;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.mcp.McpConnection;
import io.github.bubbletea007.ji.mcp.McpPlugin;
import io.github.bubbletea007.ji.middleware.Compactor;
import io.github.bubbletea007.ji.session.SessionEvent;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;
import io.github.bubbletea007.ji.workspace.CommandRunner;
import io.github.bubbletea007.ji.workspace.SandboxPolicy;
import io.github.bubbletea007.ji.workspace.Workspace;

import static org.assertj.core.api.Assertions.assertThat;

class JiAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JiModelsAutoConfiguration.class,
                    JiWorkspaceAutoConfiguration.class,
                    JiSessionJsonlAutoConfiguration.class,
                    JiSkillsAutoConfiguration.class,
                    JiMcpAutoConfiguration.class,
                    JiAutoConfiguration.class));

    interface WeatherApi {
        @Tool("Get weather for a city")
        String weather(@Description("City name") String city);
    }

    static class WeatherService implements WeatherApi {
        @Override
        public String weather(String city) {
            return "Sunny in " + city;
        }
    }

    @Configuration
    static class LazyToolConfig {
        static final AtomicBoolean LAZY_CREATED = new AtomicBoolean();

        @Bean
        @Lazy
        WeatherService lazyToolBean() {
            LAZY_CREATED.set(true);
            return new WeatherService();
        }
    }

    @Test
    void configuresMultipleNamedModelsViaBeanRegistrarAndFailsFastOnAmbiguity() {
        HttpInterceptor interceptor = HttpInterceptor.beforeRequest(call -> call.withBody("x", 1));
        runner.withPropertyValues(
                        "ji.models.deepseek.provider=deepseek",
                        "ji.models.deepseek.base-url=https://api.deepseek.com/v1",
                        "ji.models.deepseek.extra-body.thinking.type=enabled",
                        "ji.models.deepseek.model=deepseek-v4-pro",
                        "ji.models.deepseek.max-sse-frame-bytes=8MB",
                        "ji.models.deepseek.api-key=test-ds-key",
                        "ji.models.claude.type=anthropic",
                        "ji.models.claude.model=claude-sonnet-5-5",
                        "ji.models.claude.api-key=test-ant-key",
                        "ji.models.claude.headers.x-tenant=acme",
                        "ji.models.claude.extra-body.cache_control.type=ephemeral",
                        "ji.models.claude.extra-body.cache_control.ttl=1h",
                        "ji.models.claude.primary=true",
                        "ji.models.gemini.type=gemini",
                        "ji.models.gemini.model=gemini-2.5-pro",
                        "ji.models.gemini.api-key=test-gem-key",
                        "ji.session.compaction.enabled=true",
                        "ji.session.compaction.model=deepseek",
                        "ji.session.compaction.reserve-tokens=4096",
                        "ji.agent.system-prompt=You are Ji.",
                        "ji.agent.max-turns=12",
                        "ji.agent.max-handoffs=4")
                .withBean(HttpInterceptor.class, () -> interceptor)
                .withBean(AgentBuilderCustomizer.class, () -> b -> b.appendSystemPrompt("Customized."))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(ChatModel.class)).containsOnlyKeys("deepseek", "claude", "gemini");
                    assertThat(ctx).hasSingleBean(Compactor.class);
                    assertThat(ctx).doesNotHaveBean(McpPlugin.class);
                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.model().info().provider()).isEqualTo("anthropic");
                    assertThat(agent.options().thinkingLevel()).isNull();
                    assertThat(agent.systemPrompt()).isEqualTo("You are Ji.\n\nCustomized.");
                    assertThat(agent.maxTurns()).isEqualTo(12);
                    assertThat(agent.maxHandoffs()).isEqualTo(4);
                    assertThat(agent.interceptors()).anyMatch(Compactor.class::isInstance);
                    ModelRegistry registry = ctx.getBean(ModelRegistry.class);
                    assertThat(registry.find("deepseek", "deepseek-v4-pro")).isPresent();
                    assertThat(registry.find("anthropic", "claude-sonnet-5-5")).isPresent();
                    JiProperties props = ctx.getBean(JiProperties.class);
                    assertThat(props.models().get("claude").headers()).containsEntry("x-tenant", "acme");
                    assertThat(props.models().get("claude").extraBody())
                            .containsEntry("cache_control", Map.of("type", "ephemeral", "ttl", "1h"));
                    assertThat(props.models().get("claude").toString())
                            .doesNotContain("test-ant-key")
                            .contains("apiKey=***");
                    assertThat(props.models().get("deepseek").maxSseFrameBytes())
                            .isEqualTo(org.springframework.util.unit.DataSize.ofMegabytes(8));
                    assertThat(registry.find("gemini", "gemini-2.5-pro")).isPresent();
                });

        // Verify declarative MCP server property conversion (HTTP stateless + STDIO)
        McpConnection.ServerConfig httpCfg = JiMcpAutoConfiguration.toServerConfig(
                "docs",
                new JiProperties.McpServerProps(
                        null,
                        null,
                        List.of(),
                        Map.of(),
                        "https://mcp.example.test",
                        Map.of("Authorization", "Bearer t"),
                        java.time.Duration.ofSeconds(15),
                        JiProperties.McpProtocol.STATELESS));
        assertThat(httpCfg).isInstanceOfSatisfying(McpConnection.ServerConfig.Http.class, h -> {
            assertThat(h.url()).isEqualTo("https://mcp.example.test");
            assertThat(h.protocol()).isEqualTo(McpConnection.Protocol.STATELESS);
        });
        McpConnection.ServerConfig stdioCfg = JiMcpAutoConfiguration.toServerConfig(
                "git",
                new JiProperties.McpServerProps(
                        null,
                        "mcp-git",
                        List.of("--stdio"),
                        Map.of("DEBUG", "1"),
                        null,
                        Map.of(),
                        null,
                        JiProperties.McpProtocol.AUTO));
        assertThat(stdioCfg).isInstanceOfSatisfying(McpConnection.ServerConfig.Stdio.class, s -> {
            assertThat(s.command()).isEqualTo("mcp-git");
            assertThat(s.args()).containsExactly("--stdio");
        });

        // Multiple models without primary or ji.agent.model fails fast
        runner.withPropertyValues(
                        "ji.models.a.model=gpt-5-mini",
                        "ji.models.b.type=anthropic",
                        "ji.models.b.model=claude-sonnet-4-6")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("ji.agent.model");
                });

        // Negative numeric guardrails fail fast during property binding
        runner.withPropertyValues("ji.agent.max-turns=-1")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("ji.mcp.max-output-chars=-5")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void discoversCglibProxiedToolInterfacesSkipsLazyBeansAndIsolatesFaultyEventListeners() {
        AtomicInteger aopCalls = new AtomicInteger();
        ProxyFactory pf = new ProxyFactory(new WeatherService());
        pf.setProxyTargetClass(true);
        pf.addAdvice((MethodInterceptor) inv -> {
            aopCalls.incrementAndGet();
            return inv.proceed();
        });
        WeatherService cglibProxy = (WeatherService) pf.getProxy();

        var agentEvents = new ArrayList<AgentEvent>();
        var sessionEvents = new ArrayList<SessionEvent>();
        LazyToolConfig.LAZY_CREATED.set(false);

        runner.withBean(
                        ChatModel.class,
                        () -> stubModel(
                                new Message.Assistant(
                                        List.of(new Content.ToolCall("c1", "weather", Map.of("city", "Tokyo"))),
                                        "stub",
                                        "stub-1",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                textReply("Sunny in Tokyo!")))
                .withBean(SessionStore.class, SessionStore::inMemory)
                .withBean(WeatherService.class, () -> cglibProxy)
                .withUserConfiguration(LazyToolConfig.class)
                .withBean("recordingAgent", AgentEvent.Listener.class, () -> agentEvents::add)
                .withBean("faultyAgent", AgentEvent.Listener.class, () -> ev -> {
                    throw new RuntimeException("agent listener boom");
                })
                .withBean("recordingSession", SessionEvent.Listener.class, () -> sessionEvents::add)
                .withBean("faultySession", SessionEvent.Listener.class, () -> ev -> {
                    throw new RuntimeException("session listener boom");
                })
                .withBean(SessionManagerBuilderCustomizer.class, () -> b -> b.cwd("/custom/spring"))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(LazyToolConfig.LAZY_CREATED.get()).isFalse();
                    var manager = ctx.getBean(SessionManager.class);
                    try (var session = manager.open("spring-1")) {
                        assertThat(session.run("Weather?").text()).isEqualTo("Sunny in Tokyo!");
                    }
                    assertThat(ctx.getBean(SessionStore.class).loadHeader("spring-1"))
                            .isPresent()
                            .get()
                            .extracting(h -> h.cwd())
                            .isEqualTo("/custom/spring");
                    assertThat(aopCalls.get()).isEqualTo(1);
                    assertThat(agentEvents).anyMatch(AgentEvent.AgentEnd.class::isInstance);
                    assertThat(sessionEvents).anyMatch(SessionEvent.Started.class::isInstance);
                    assertThat(sessionEvents).anyMatch(SessionEvent.Closed.class::isInstance);
                });
    }

    @Test
    void autoWiresWorkspaceAndSharedSessionStoreAndBacksOffWithoutJiAgent(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "Spring workspace guidance.");

        // Workspace alone (even without ji.session.dir) seamlessly wires Workspace + SessionStore + SessionManager
        runner.withBean(ChatModel.class, () -> stubModel(textReply("ready")))
                .withPropertyValues("ji.workspace.path=" + workspace, "ji.workspace.tools=read-only")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(Workspace.class);
                    assertThat(ctx).hasSingleBean(SessionStore.class);
                    assertThat(ctx).hasSingleBean(SessionManager.class);

                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.tools())
                            .extracting(AgentTool::name)
                            .containsExactlyInAnyOrder("read", "ls", "find", "grep");
                    assertThat(agent.systemPrompt()).contains("Spring workspace guidance.");

                    try (var session = ctx.getBean(SessionManager.class).open("boot-1")) {
                        assertThat(session.run("ping").text()).isEqualTo("ready");
                    }
                    assertThat(workspace.resolve(".ji/sessions/boot-1.jsonl")).exists();
                });

        // Configured workspace properties without ji-workspace fail fast with an actionable message
        runner.withClassLoader(new FilteredClassLoader(
                        "io.github.bubbletea007.ji.workspace.",
                        "io.github.bubbletea007.ji.session.jsonl.",
                        "io.github.bubbletea007.ji.skills.",
                        "io.github.bubbletea007.ji.mcp."))
                .withBean(ChatModel.class, () -> stubModel(textReply("core-only")))
                .withPropertyValues("ji.workspace.path=" + workspace, "ji.workspace.tools=all")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("io.github.bubbletea007:ji-workspace");
                });

        // Blank ji.models.<name>.model fails fast at startup with clear diagnostic
        runner.withPropertyValues("ji.models.broken.api-key=secret").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).isInstanceOf(JiConfigurationException.class);
            assertThat(ctx.getStartupFailure()).hasMessageContaining("ji.models.broken.model");
        });

        // Compatible model without explicit provider defaults provider to its logical bean name
        runner.withPropertyValues(
                        "ji.models.ollama.base-url=http://localhost:11434/v1",
                        "ji.models.ollama.model=llama3",
                        "ji.models.ollama.api-key=local",
                        "ji.models.ollama.ttfb-timeout=15s",
                        "ji.models.ollama.idle-timeout=30s",
                        "ji.models.ollama.total-timeout=90s")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ChatModel ollama = ctx.getBean("ollama", ChatModel.class);
                    assertThat(ollama.info().provider()).isEqualTo("ollama");
                });

        // Workspace without explicit ji.workspace.tools defaults safely to NONE (zero file/bash tools)
        runner.withBean(ChatModel.class, () -> stubModel(textReply("safe")))
                .withPropertyValues("ji.workspace.path=" + workspace)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(Agent.class).tools()).isEmpty();
                });

        // Configured ji.mcp.servers.* without MCP SDK on classpath fails fast instead of silently skipping
        runner.withClassLoader(new FilteredClassLoader("io.modelcontextprotocol."))
                .withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withPropertyValues("ji.mcp.servers.docs.url=https://mcp.example.test")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("io.modelcontextprotocol.sdk:mcp");
                });

        // McpServerProps redacts secrets in toString()
        var serverProps = new JiProperties.McpServerProps(
                JiProperties.McpTransport.HTTP,
                null,
                List.of(),
                Map.of("API_TOKEN", "secret-env"),
                "https://mcp.example.test",
                Map.of("Authorization", "Bearer secret-hdr", "X-Env", "prod"),
                java.time.Duration.ofSeconds(10),
                JiProperties.McpProtocol.AUTO);
        assertThat(serverProps.toString())
                .doesNotContain("secret-env")
                .doesNotContain("secret-hdr")
                .contains("X-Env=prod");
    }

    @Test
    void customCommandRunnerAndSandboxPolicyBeansAreAppliedToWorkspace(@TempDir Path workspace) {
        CommandRunner runnerBean = new CommandRunner() {
            @Override
            public Capabilities capabilities() {
                return new Capabilities(true, true);
            }

            @Override
            public Result run(
                    Command command, SandboxPolicy policy, CancellationToken cancellation, Consumer<String> progress) {
                return new Result(0, "custom-ok", false);
            }
        };
        SandboxPolicy policyBean = SandboxPolicy.host().withNetwork(SandboxPolicy.NetworkAccess.DENY);

        runner.withBean(ChatModel.class, () -> stubModel(textReply("ready")))
                .withBean(CommandRunner.class, () -> runnerBean)
                .withBean(SandboxPolicy.class, () -> policyBean)
                .withPropertyValues("ji.workspace.path=" + workspace, "ji.workspace.tools=all")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    Workspace workspaceBean = ctx.getBean(Workspace.class);
                    assertThat(workspaceBean.commandRunner()).isSameAs(runnerBean);
                    assertThat(workspaceBean.sandboxPolicy()).isSameAs(policyBean);
                });
    }

    @Test
    void compactionModelConfigurationErrorNamesCompactionProperty() {
        runner.withPropertyValues(
                        "ji.models.a.model=gpt-5-mini",
                        "ji.models.b.type=anthropic",
                        "ji.models.b.model=claude-sonnet-4-6",
                        "ji.agent.model=a",
                        "ji.session.compaction.enabled=true",
                        "ji.session.compaction.model=missing")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("ji.session.compaction.model");
                });
    }

    private static Message.Assistant textReply(String text) {
        return new Message.Assistant(List.of(Content.text(text)), "stub", "stub-1", Usage.ZERO, StopReason.STOP, null);
    }

    @Test
    void pureStarterStartsWithoutBatteriesAndFailsFastWhenBatteriesPropertiesNeedJiAgent() {
        FilteredClassLoader withoutBatteries = new FilteredClassLoader(
                "io.github.bubbletea007.ji.workspace.",
                "io.github.bubbletea007.ji.session.jsonl.",
                "io.github.bubbletea007.ji.skills.",
                "io.github.bubbletea007.ji.mcp.");

        runner.withClassLoader(withoutBatteries)
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(Agent.class);
                    assertThat(ctx).doesNotHaveBean(Workspace.class);
                    assertThat(ctx).doesNotHaveBean(SessionStore.class);
                });

        runner.withClassLoader(withoutBatteries)
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .withPropertyValues("ji.session.dir=./sessions")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("ji.session.dir");
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("io.github.bubbletea007:ji-session-jsonl");
                });

        runner.withClassLoader(withoutBatteries)
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .withBean(SessionStore.class, SessionStore::inMemory)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(SessionManager.class);
                });

        // Blank values must not be treated as configured batteries paths.
        runner.withClassLoader(withoutBatteries)
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .withPropertyValues("ji.workspace.path=", "ji.session.dir=")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void mcpServersWithoutEitherOptionalModuleFailsFastMentioningJiMcp() {
        runner.withClassLoader(new FilteredClassLoader("io.github.bubbletea007.ji.mcp."))
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .withPropertyValues("ji.mcp.servers.docs.url=https://mcp.example.test")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("io.github.bubbletea007:ji-mcp")
                            .hasStackTraceContaining("io.modelcontextprotocol.sdk:mcp");
                });

        runner.withClassLoader(new FilteredClassLoader("io.modelcontextprotocol."))
                .withBean(ChatModel.class, () -> stubModel(textReply("core")))
                .withPropertyValues("ji.mcp.servers.docs.url=https://mcp.example.test")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("io.github.bubbletea007:ji-mcp")
                            .hasStackTraceContaining("io.modelcontextprotocol.sdk:mcp");
                });
    }

    @Test
    void mcpTransportConfigurationErrorsUseActionableFailureAnalysis() {
        JiConfigurationException httpError;
        try {
            JiMcpAutoConfiguration.toServerConfig(
                    "bad",
                    new JiProperties.McpServerProps(
                            JiProperties.McpTransport.HTTP,
                            null,
                            List.of(),
                            Map.of(),
                            null,
                            Map.of(),
                            null,
                            JiProperties.McpProtocol.AUTO));
            throw new AssertionError("Expected missing URL failure");
        } catch (JiConfigurationException e) {
            httpError = e;
        }
        FailureAnalysis httpAnalysis =
                new JiFailureAnalyzer().analyze(new BeanCreationException("mcp config", httpError));
        assertThat(httpAnalysis).isNotNull();
        assertThat(httpAnalysis.getDescription())
                .contains("ji.mcp.servers.bad.url")
                .contains("HTTP transport");
        assertThat(httpAnalysis.getAction()).contains("ji.mcp.servers.bad.url");

        JiConfigurationException stdioError;
        try {
            JiMcpAutoConfiguration.toServerConfig(
                    "bad2",
                    new JiProperties.McpServerProps(
                            JiProperties.McpTransport.STDIO,
                            null,
                            List.of(),
                            Map.of(),
                            null,
                            Map.of(),
                            null,
                            JiProperties.McpProtocol.AUTO));
            throw new AssertionError("Expected missing command failure");
        } catch (JiConfigurationException e) {
            stdioError = e;
        }
        FailureAnalysis stdioAnalysis =
                new JiFailureAnalyzer().analyze(new BeanCreationException("mcp config", stdioError));
        assertThat(stdioAnalysis).isNotNull();
        assertThat(stdioAnalysis.getDescription())
                .contains("ji.mcp.servers.bad2.command")
                .contains("STDIO transport");
        assertThat(stdioAnalysis.getAction()).contains("ji.mcp.servers.bad2.command");
    }

    @Test
    void executorModeResolvesSpringBeansAndFailsFastOnAmbiguity() {
        Executor applicationTaskExecutor = command -> command.run();
        Executor customExecutor = command -> command.run();

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("applicationTaskExecutor", Executor.class, () -> applicationTaskExecutor)
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isNotSameAs(applicationTaskExecutor));

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("applicationTaskExecutor", Executor.class, () -> applicationTaskExecutor)
                .withPropertyValues("spring.threads.virtual.enabled=true")
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isSameAs(applicationTaskExecutor));

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("applicationTaskExecutor", Executor.class, () -> applicationTaskExecutor)
                .withPropertyValues("ji.agent.executor-mode=spring")
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isSameAs(applicationTaskExecutor));

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean(Executor.class, () -> customExecutor)
                .withPropertyValues("ji.agent.executor-mode=spring")
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isSameAs(customExecutor));

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("applicationTaskExecutor", Executor.class, () -> applicationTaskExecutor)
                .withPropertyValues("ji.agent.executor-mode=virtual")
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isNotSameAs(applicationTaskExecutor));

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("firstExecutor", Executor.class, () -> applicationTaskExecutor)
                .withBean("secondExecutor", Executor.class, () -> customExecutor)
                .withPropertyValues("ji.agent.executor-mode=spring")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("firstExecutor")
                            .hasStackTraceContaining("secondExecutor");
                });

        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("applicationTaskExecutor", Executor.class, () -> applicationTaskExecutor)
                .withBean(AgentBuilderCustomizer.class, () -> builder -> builder.executor(customExecutor))
                .withPropertyValues("ji.agent.executor-mode=spring")
                .run(ctx -> assertThat(ctx.getBean(Agent.class).executor()).isSameAs(customExecutor));
    }

    @Test
    void autoConfigurationOrderingHoldsEvenWhenRegisteredInReverseOrder(@TempDir Path workspace) {
        ApplicationContextRunner reversed = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JiAutoConfiguration.class,
                        JiMcpAutoConfiguration.class,
                        JiSkillsAutoConfiguration.class,
                        JiSessionJsonlAutoConfiguration.class,
                        JiWorkspaceAutoConfiguration.class,
                        JiModelsAutoConfiguration.class));
        reversed.withPropertyValues(
                        "ji.models.fast.model=gpt-5-mini",
                        "ji.models.fast.api-key=test-key",
                        "ji.workspace.path=" + workspace)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ChatModel.class);
                    assertThat(ctx).hasSingleBean(Workspace.class);
                    assertThat(ctx).hasSingleBean(SessionStore.class);
                    assertThat(ctx).hasSingleBean(Agent.class);
                    assertThat(ctx).hasSingleBean(SessionManager.class);
                });
    }

    interface OrderApi {
        String orderStatus(String orderId);
    }

    static class OrderServiceImpl implements OrderApi {
        @Override
        @Tool("Look up order status")
        public String orderStatus(@Description("Order ID") String orderId) {
            return "shipped:" + orderId;
        }
    }

    static class DuplicateWeatherService {
        @Tool("Duplicate weather tool")
        public String weather(String city) {
            return city;
        }
    }

    @Test
    void springBoot4UpgradesPrototypeBuilderJdkProxyToolsObservationBlankPathGuardAndOverrides(@TempDir Path dir)
            throws Exception {
        // 1. Blank ji.workspace.path / ji.session.dir with ji-agent ON classpath must NEVER mount CWD!
        runner.withBean(ChatModel.class, () -> stubModel(textReply("safe")))
                .withPropertyValues("ji.workspace.path=", "ji.session.dir=   ")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(Workspace.class);
                    assertThat(ctx).doesNotHaveBean(SessionStore.class);
                });

        // 2. Standalone ji.session.dir creates JsonlSessionStore without Workspace
        runner.withBean(ChatModel.class, () -> stubModel(textReply("stored")))
                .withPropertyValues("ji.session.dir=" + dir, "ji.session.max-active-sessions=16")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(Workspace.class);
                    assertThat(ctx).hasSingleBean(SessionStore.class);
                    assertThat(ctx).hasSingleBean(SessionManager.class);
                });

        // 3. Prototype Agent.Builder + JDK dynamic proxy @Tool on impl class + Micrometer Observation
        AtomicInteger proxyInvocations = new AtomicInteger();
        ProxyFactory jdkPf = new ProxyFactory(new OrderServiceImpl());
        jdkPf.setInterfaces(OrderApi.class);
        jdkPf.addAdvice((MethodInterceptor) inv -> {
            proxyInvocations.incrementAndGet();
            return inv.proceed();
        });
        OrderApi jdkProxy = (OrderApi) jdkPf.getProxy();

        List<String> observedNames = new ArrayList<>();
        io.micrometer.observation.ObservationRegistry obsRegistry =
                io.micrometer.observation.ObservationRegistry.create();
        obsRegistry.observationConfig().observationHandler(new io.micrometer.observation.ObservationHandler<>() {
            @Override
            public boolean supportsContext(io.micrometer.observation.Observation.Context context) {
                return true;
            }

            @Override
            public void onStart(io.micrometer.observation.Observation.Context context) {
                observedNames.add(context.getName());
            }
        });

        runner.withBean(
                        ChatModel.class,
                        () -> stubModel(
                                new Message.Assistant(
                                        List.of(Content.toolCall("tc1", "orderStatus", Map.of("orderId", "A-1"))),
                                        "stub",
                                        "stub-1",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                textReply("Order A-1 shipped")))
                .withBean("orderService", OrderServiceImpl.class, () -> {
                    ProxyFactory pf = new ProxyFactory(new OrderServiceImpl());
                    pf.setProxyTargetClass(true);
                    return (OrderServiceImpl) pf.getProxy();
                })
                .withBean(io.micrometer.observation.ObservationRegistry.class, () -> obsRegistry)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(Agent.Builder.class);
                    Agent agent = ctx.getBean(Agent.class);
                    assertThat(agent.toBuilder().build()).isNotSameAs(agent);
                    assertThat(agent.run("status?").text()).isEqualTo("Order A-1 shipped");
                    assertThat(observedNames).contains("ji.agent.run", "ji.agent.model", "ji.agent.tool");
                });

        // Direct JDK dynamic proxy discovery via AgentTools.discover(proxy, AopUtils.getTargetClass(proxy))
        List<AgentTool<?>> jdkDiscovered =
                JiAutoConfiguration.discoverTools("orderApi", jdkProxy).tools();
        assertThat(jdkDiscovered).extracting(AgentTool::name).containsExactly("orderStatus");
        @SuppressWarnings("unchecked")
        AgentTool<Map<String, Object>> orderTool = (AgentTool<Map<String, Object>>) jdkDiscovered.getFirst();
        var orderRes = orderTool.execute(
                Map.of("orderId", "ORD-9"),
                AgentTool.Context.builder("c1", "orderStatus").sessionId("s1").build());
        assertThat(orderRes.text()).isEqualTo("shipped:ORD-9");
        assertThat(proxyInvocations).hasValue(1);

        // 4. Duplicate @Tool across two beans fails fast with JiConfigurationException
        runner.withBean(ChatModel.class, () -> stubModel(textReply("x")))
                .withBean("w1", WeatherService.class, WeatherService::new)
                .withBean("w2", DuplicateWeatherService.class, DuplicateWeatherService::new)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasStackTraceContaining("Duplicate @Tool name 'weather'");
                });

        // 5. Multiple primary=true models fail fast
        runner.withPropertyValues(
                        "ji.models.a.model=gpt-5-mini",
                        "ji.models.a.primary=true",
                        "ji.models.b.model=gpt-5",
                        "ji.models.b.primary=true")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).isInstanceOf(JiConfigurationException.class);
                    assertThat(ctx.getStartupFailure()).hasMessageContaining("primary=true");
                });

        // 6. User @Bean ChatModel overrides YAML entry of the same name + ModelsBuilderCustomizer applies
        ChatModel customOverride = stubModel(textReply("override"));
        List<String> customizedModels = new ArrayList<>();
        runner.withPropertyValues(
                        "ji.models.fast.model=gpt-5-mini",
                        "ji.models.fast.api-key=k1",
                        "ji.models.slow.model=gpt-5",
                        "ji.models.slow.api-key=k2",
                        "ji.agent.model=fast")
                .withBean("fast", ChatModel.class, () -> customOverride)
                .withBean(ModelsBuilderCustomizer.class, () -> (name, builder) -> customizedModels.add(name))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean("fast", ChatModel.class)).isSameAs(customOverride);
                    assertThat(ctx.getBean("slow", ChatModel.class)).isNotNull();
                    assertThat(customizedModels).containsExactly("slow");
                });
    }

    @Test
    void virtualExecutorAutoWrapsTaskDecoratorAndObservationPropertyDisablesInterceptor() {
        ThreadLocal<String> mdc = new ThreadLocal<>();
        List<String> seenContexts = new java.util.concurrent.CopyOnWriteArrayList<>();
        org.springframework.core.task.TaskDecorator decorator = runnable -> {
            String captured = mdc.get();
            return () -> {
                mdc.set(captured);
                try {
                    runnable.run();
                } finally {
                    mdc.remove();
                }
            };
        };
        AgentTool<Void> probe = AgentTool.of("probe", "Probe MDC", () -> {
                    seenContexts.add(String.valueOf(mdc.get()));
                    return io.github.bubbletea007.ji.core.ToolResult.text("ok");
                })
                .readOnly();

        runner.withBean(
                        ChatModel.class,
                        () -> stubModel(
                                new Message.Assistant(
                                        List.of(
                                                Content.toolCall("p1", "probe", Map.of()),
                                                Content.toolCall("p2", "probe", Map.of())),
                                        "stub",
                                        "stub-1",
                                        Usage.ZERO,
                                        StopReason.TOOL_USE,
                                        null),
                                textReply("done")))
                .withBean(AgentTool.class, () -> probe)
                .withBean(org.springframework.core.task.TaskDecorator.class, () -> decorator)
                .withBean(
                        io.micrometer.observation.ObservationRegistry.class,
                        io.micrometer.observation.ObservationRegistry::create)
                .withPropertyValues("ji.agent.observation.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean("jiObservationInterceptor");
                    mdc.set("trace-42");
                    try {
                        assertThat(ctx.getBean(Agent.class).run("go").text()).isEqualTo("done");
                    } finally {
                        mdc.remove();
                    }
                    assertThat(seenContexts).containsExactly("trace-42", "trace-42");
                });
    }

    private static ChatModel stubModel(Message.Assistant... replies) {
        Queue<Message.Assistant> queue = new ArrayDeque<>(List.of(replies));
        ModelInfo info = new ModelInfo("stub", "stub-1", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                return queue.remove();
            }
        };
    }
}
