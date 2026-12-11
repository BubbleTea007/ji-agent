package io.github.bubbletea007.ji.spring;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.core.type.AnnotationMetadata;

import io.github.bubbletea007.ji.agent.JsonlSessionStore;
import io.github.bubbletea007.ji.agent.Workspace;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.HttpInterceptor;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.Timeouts;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.AgentTools;
import io.github.bubbletea007.ji.mcp.McpConnection;
import io.github.bubbletea007.ji.mcp.McpPlugin;
import io.github.bubbletea007.ji.session.Compactor;
import io.github.bubbletea007.ji.session.SessionEvent;
import io.github.bubbletea007.ji.session.SessionInterceptor;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Unified, lifecycle-safe Spring Boot 4 auto-configuration for {@code ji-agent}.
 *
 * <p>Registers unlimited named {@link ChatModel} beans from {@code ji.models.<name>.*}, optional
 * {@code Workspace} and {@code JsonlSessionStore} beans when {@code ji-agent} is on the classpath,
 * and a thread-safe singleton {@link Agent}, {@link ModelRegistry}, and {@link SessionManager}.
 */
@AutoConfiguration
@EnableConfigurationProperties(JiProperties.class)
@Import(JiAutoConfiguration.CoreConfiguration.class)
public class JiAutoConfiguration {

    private static final String DISCOVERED_TOOLS_PREFIX = "ji.discoveredTools#";

    record DiscoveredTools(List<AgentTool<?>> tools) {}

    @Configuration(proxyBeanMethods = false)
    @Import({
        ModelsConfiguration.class,
        WorkspaceConfiguration.class,
        McpConfiguration.class,
        MissingMcpDependencyConfiguration.class
    })
    static class CoreConfiguration {

        @Bean
        @ConditionalOnProperty(
                prefix = "ji.agent",
                name = "scan-tool-beans",
                havingValue = "true",
                matchIfMissing = true)
        static BeanDefinitionRegistryPostProcessor jiAnnotatedToolRegistrar() {
            return new AnnotatedToolRegistrar();
        }

        @Bean
        @ConditionalOnBean(ChatModel.class)
        @ConditionalOnProperty(prefix = "ji.session.compaction", name = "enabled", havingValue = "true")
        @ConditionalOnMissingBean
        Compactor jiCompactor(
                JiProperties properties, ObjectProvider<ChatModel> primaryModel, Map<String, ChatModel> models) {
            JiProperties.CompactionProps cfg = properties.session().compaction();
            String targetModel = (cfg.model() != null && !cfg.model().isBlank())
                    ? cfg.model()
                    : properties.agent().model();
            ChatModel summarizer = resolvePrimaryModel(targetModel, primaryModel, models);
            Compactor compactor = Compactor.of(summarizer, cfg.reserveTokens(), cfg.keepRecentTokens());
            return cfg.contextWindow() != null ? compactor.withContextWindow(cfg.contextWindow()) : compactor;
        }

        @Bean
        @ConditionalOnBean(ChatModel.class)
        @ConditionalOnMissingBean
        Agent jiAgent(
                JiProperties properties,
                ObjectProvider<ChatModel> primaryModel,
                Map<String, ChatModel> models,
                ObjectProvider<AgentTool<?>> tools,
                ObjectProvider<DiscoveredTools> discoveredTools,
                ObjectProvider<AgentInterceptor> interceptors,
                ObjectProvider<AgentPlugin> plugins,
                ObjectProvider<AgentEvent.Listener> eventListeners,
                ObjectProvider<AgentBuilderCustomizer> customizers) {
            JiProperties.AgentProps cfg = properties.agent();
            ChatModel model = resolvePrimaryModel(cfg.model(), primaryModel, models);
            ChatOptions.Builder options = ChatOptions.builder();
            if (cfg.thinkingLevel() != null) options.thinkingLevel(cfg.thinkingLevel());
            if (cfg.maxTokens() != null) options.maxTokens(cfg.maxTokens());
            if (cfg.temperature() != null) options.temperature(cfg.temperature());

            Agent.Builder builder = Agent.builder(model)
                    .systemPrompt(cfg.systemPrompt())
                    .options(options.build())
                    .toolExecutionMode(cfg.toolExecutionMode())
                    .maxTurns(cfg.maxTurns())
                    .maxHandoffs(cfg.maxHandoffs())
                    .runTimeout(cfg.runTimeout())
                    .maxTotalTokens(cfg.maxTotalTokens())
                    .tools(tools.orderedStream().toList())
                    .interceptors(interceptors.orderedStream().toList())
                    .plugins(plugins.orderedStream().toList());
            eventListeners.orderedStream().forEach(builder::onEvent);
            if (cfg.scanToolBeans()) {
                discoveredTools.orderedStream().forEach(d -> builder.tools(d.tools()));
            }
            customizers.orderedStream().forEach(c -> c.customize(builder));
            return builder.build();
        }

        @Bean
        @ConditionalOnMissingBean
        ModelRegistry jiModelRegistry(ObjectProvider<ChatModel> models) {
            return ModelRegistry.of(models.orderedStream().toList());
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnSingleCandidate(Agent.class)
        @ConditionalOnBean(SessionStore.class)
        @ConditionalOnMissingBean
        SessionManager jiSessionManager(
                Agent agent,
                SessionStore store,
                ModelRegistry modelRegistry,
                JiProperties properties,
                ObjectProvider<SessionInterceptor> interceptors,
                ObjectProvider<SessionEvent.Listener> listeners,
                ObjectProvider<SessionManagerBuilderCustomizer> customizers) {
            SessionManager.Builder builder = SessionManager.builder(agent, store)
                    .modelRegistry(modelRegistry)
                    .interceptors(interceptors.orderedStream().toList())
                    .listeners(listeners.orderedStream().toList());
            String cwd = properties.session().cwd();
            if (cwd == null || cwd.isBlank()) cwd = properties.workspace().path();
            if (cwd != null && !cwd.isBlank()) builder.cwd(cwd);
            customizers.orderedStream().forEach(c -> c.customize(builder));
            return builder.build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import(ModelsRegistrar.class)
    static class ModelsConfiguration {}

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.github.bubbletea007.ji.agent.Workspace")
    static class WorkspaceConfiguration {

        @Bean
        @ConditionalOnProperty(prefix = "ji.workspace", name = "path")
        @ConditionalOnMissingBean
        Workspace jiWorkspace(JiProperties properties) {
            JiProperties.WorkspaceProps ws = properties.workspace();
            Workspace.ToolsMode mode = switch (ws.tools()) {
                case ALL -> Workspace.ToolsMode.ALL;
                case READ_ONLY -> Workspace.ToolsMode.READ_ONLY;
                case NONE -> Workspace.ToolsMode.NONE;
            };
            Workspace workspace = Workspace.of(Path.of(ws.path()))
                    .withTools(mode)
                    .withConfine(ws.confine())
                    .withLoadResources(ws.loadResources())
                    .withFsyncSessions(properties.session().fsync())
                    .withInheritFullBashEnv(ws.inheritFullBashEnv())
                    .bashEnvAllowlist(ws.bashEnvAllowlist());
            String sessDir = properties.session().dir();
            if (sessDir != null && !sessDir.isBlank()) {
                workspace = workspace.withSessionsDirectory(Path.of(sessDir));
            }
            return workspace;
        }

        @Bean
        @ConditionalOnProperty(prefix = "ji.session", name = "dir")
        @ConditionalOnMissingBean(SessionStore.class)
        SessionStore jiJsonlSessionStore(JiProperties properties, ObjectProvider<Workspace> workspace) {
            Path targetDir =
                    Path.of(properties.session().dir()).toAbsolutePath().normalize();
            Workspace ws = workspace.getIfAvailable();
            if (ws != null && ws.sessionsDirectory().equals(targetDir)) return ws.sessionStore();
            return new JsonlSessionStore(targetDir, properties.session().fsync());
        }

        @Bean
        @ConditionalOnBean(Workspace.class)
        @ConditionalOnMissingBean(SessionStore.class)
        SessionStore jiWorkspaceSessionStore(Workspace workspace) {
            return workspace.sessionStore();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"io.github.bubbletea007.ji.mcp.McpPlugin", "io.modelcontextprotocol.client.McpClient"})
    static class McpConfiguration {

        @Bean(destroyMethod = "close")
        @Conditional(OnMcpServersCondition.class)
        @ConditionalOnMissingBean
        McpPlugin jiMcpPlugin(JiProperties properties) {
            JiProperties.McpProps mcp = properties.mcp();
            List<McpConnection.ServerConfig> configs =
                    new ArrayList<>(mcp.servers().size());
            mcp.servers().forEach((name, s) -> configs.add(toServerConfig(name, s)));
            McpPlugin plugin = McpPlugin.connect(configs.toArray(McpConnection.ServerConfig[]::new));
            if (mcp.prefixToolNames() != null) plugin = plugin.withPrefixToolNames(mcp.prefixToolNames());
            if (mcp.maxOutputChars() > 0) plugin = plugin.withMaxOutputChars(mcp.maxOutputChars());
            if (mcp.trustAnnotations()) plugin = plugin.withTrustAnnotations(true);
            return plugin;
        }

        static McpConnection.ServerConfig toServerConfig(String name, JiProperties.McpServerProps s) {
            McpConnection.Protocol protocol = switch (s.protocol()) {
                case AUTO -> McpConnection.Protocol.AUTO;
                case SESSION -> McpConnection.Protocol.SESSION;
                case STATELESS -> McpConnection.Protocol.STATELESS;
            };
            JiProperties.McpTransport transport = s.transport();
            if (transport == null) {
                transport = (s.url() != null && !s.url().isBlank())
                        ? JiProperties.McpTransport.HTTP
                        : JiProperties.McpTransport.STDIO;
            }
            if (transport == JiProperties.McpTransport.HTTP) {
                if (s.url() == null || s.url().isBlank()) {
                    throw new IllegalArgumentException(
                            "ji.mcp.servers." + name + ".url is required for HTTP transport");
                }
                return new McpConnection.ServerConfig.Http(name, s.url(), s.headers(), null, s.timeout(), protocol);
            }
            if (s.command() == null || s.command().isBlank()) {
                throw new IllegalArgumentException(
                        "ji.mcp.servers." + name + ".command is required for STDIO transport");
            }
            return new McpConnection.ServerConfig.Stdio(name, s.command(), s.args(), s.env(), s.timeout(), protocol);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(OnMcpServersCondition.class)
    @ConditionalOnMissingClass("io.modelcontextprotocol.client.McpClient")
    static class MissingMcpDependencyConfiguration {
        MissingMcpDependencyConfiguration() {
            throw new IllegalStateException("Configured ji.mcp.servers.* requires the optional MCP client SDK "
                    + "(io.modelcontextprotocol.sdk:mcp) on the classpath.");
        }
    }

    static final class OnMcpServersCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Map<String, JiProperties.McpServerProps> servers = Binder.get(context.getEnvironment())
                    .bind("ji.mcp.servers", Bindable.mapOf(String.class, JiProperties.McpServerProps.class))
                    .orElse(Map.of());
            return servers.isEmpty()
                    ? ConditionOutcome.noMatch("No ji.mcp.servers.* entries configured")
                    : ConditionOutcome.match("Found " + servers.size() + " ji.mcp.servers.* entry(s)");
        }
    }

    /** Registrar creating static factory-method {@link RootBeanDefinition}s for {@code ji.models.*}. */
    static final class ModelsRegistrar implements ImportBeanDefinitionRegistrar, EnvironmentAware {
        private Environment environment;

        @Override
        public void setEnvironment(Environment environment) {
            this.environment = environment;
        }

        @Override
        public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
            Map<String, JiProperties.ModelProps> configured = Binder.get(environment)
                    .bind("ji.models", Bindable.mapOf(String.class, JiProperties.ModelProps.class))
                    .orElse(Map.of());
            configured.forEach((name, props) -> {
                if (props == null || props.model() == null || props.model().isBlank()) {
                    throw new IllegalStateException(
                            "Configured ji.models." + name + ".model is required and must not be blank");
                }
                if (registry.containsBeanDefinition(name)) {
                    throw new IllegalStateException(
                            "Configured ji.models." + name + " conflicts with existing Spring bean '" + name + "'");
                }
                RootBeanDefinition bd = new RootBeanDefinition();
                bd.setBeanClass(JiAutoConfiguration.class);
                bd.setFactoryMethodName("createModel");
                bd.setTargetType(ChatModel.class);
                bd.getConstructorArgumentValues()
                        .addIndexedArgumentValue(0, new RuntimeBeanReference(JiProperties.class));
                bd.getConstructorArgumentValues().addIndexedArgumentValue(1, name);
                bd.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
                bd.setPrimary(props.primary());
                registry.registerBeanDefinition(name, bd);
            });
        }
    }

    /**
     * Registers lightweight {@link DiscoveredTools} factory bean definitions for eager singleton
     * beans declaring {@code @Tool} methods, preserving full AOP proxy semantics, respecting
     * {@code @Lazy}, and avoiding manual {@code getBean()} calls inside {@code jiAgent}.
     */
    static final class AnnotatedToolRegistrar implements BeanDefinitionRegistryPostProcessor {
        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
            if (!(registry instanceof ConfigurableListableBeanFactory beanFactory)) return;
            for (String beanName : registry.getBeanDefinitionNames()) {
                if (beanName.startsWith(DISCOVERED_TOOLS_PREFIX) || !beanFactory.containsBeanDefinition(beanName)) {
                    continue;
                }
                BeanDefinition bd = beanFactory.getBeanDefinition(beanName);
                if (bd.isAbstract()
                        || !bd.isSingleton()
                        || bd.isLazyInit()
                        || bd.getRole() == BeanDefinition.ROLE_INFRASTRUCTURE) {
                    continue;
                }
                Class<?> beanType = beanFactory.getType(beanName, false);
                if (beanType == null
                        || Agent.class.isAssignableFrom(beanType)
                        || AgentTool.class.isAssignableFrom(beanType)
                        || AgentPlugin.class.isAssignableFrom(beanType)
                        || AgentInterceptor.class.isAssignableFrom(beanType)
                        || DiscoveredTools.class.isAssignableFrom(beanType)
                        || BeanFactoryPostProcessor.class.isAssignableFrom(beanType)
                        || BeanPostProcessor.class.isAssignableFrom(beanType)
                        || !AgentTools.hasAnnotatedMethod(beanType)) {
                    continue;
                }
                RootBeanDefinition toolDef = new RootBeanDefinition();
                toolDef.setBeanClass(JiAutoConfiguration.class);
                toolDef.setFactoryMethodName("discoverTools");
                toolDef.setTargetType(DiscoveredTools.class);
                toolDef.getConstructorArgumentValues().addIndexedArgumentValue(0, new RuntimeBeanReference(beanName));
                toolDef.setRole(BeanDefinition.ROLE_INFRASTRUCTURE);
                registry.registerBeanDefinition(DISCOVERED_TOOLS_PREFIX + beanName, toolDef);
            }
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {}
    }

    static DiscoveredTools discoverTools(Object bean) {
        return new DiscoveredTools(AgentTools.discover(bean));
    }

    /** Static factory method referenced by {@link ModelsRegistrar} bean definitions. */
    public static ChatModel createModel(
            JiProperties properties, String modelName, ObjectProvider<HttpInterceptor> interceptors) {
        JiProperties.ModelProps props = properties.models().get(modelName);
        if (props == null) {
            throw new IllegalStateException("Configured model properties not found for ji.models." + modelName);
        }
        return createModel(props, modelName, interceptors);
    }

    /** Builds a {@link ChatModel} directly from {@link JiProperties.ModelProps}. */
    public static ChatModel createModel(JiProperties.ModelProps props, ObjectProvider<HttpInterceptor> interceptors) {
        return createModel(props, null, interceptors);
    }

    private static ChatModel createModel(
            JiProperties.ModelProps props, String beanName, ObjectProvider<HttpInterceptor> interceptors) {
        Models.Builder builder = switch (props.type()) {
            case ANTHROPIC -> Models.anthropic(props.model());
            case GEMINI -> Models.gemini(props.model());
            case OPENAI -> {
                Models.Builder oai = Models.openai(props.model());
                if (props.apiMode() != null) oai.apiMode(props.apiMode());
                yield oai;
            }
        };
        builder.interceptors(interceptors.orderedStream().toList());
        if (!props.headers().isEmpty()) builder.headers(props.headers());
        if (!props.extraBody().isEmpty()) builder.extraBody(props.extraBody());
        if (props.provider() != null && !props.provider().isBlank()) {
            builder.provider(props.provider());
        } else if (props.baseUrl() != null && !props.baseUrl().isBlank() && beanName != null && !beanName.isBlank()) {
            builder.provider(beanName);
        }
        if (props.apiKey() != null && !props.apiKey().isBlank()) builder.apiKey(props.apiKey());
        if (props.baseUrl() != null && !props.baseUrl().isBlank()) builder.baseUrl(props.baseUrl());
        if (props.defaultMaxTokens() != null) builder.defaultMaxTokens(props.defaultMaxTokens());
        if (props.contextWindow() != null) builder.contextWindow(props.contextWindow());
        if (props.reasoning() != null) builder.reasoning(props.reasoning());
        if (props.ttfbTimeout() != null || props.idleTimeout() != null || props.totalTimeout() != null) {
            Timeouts timeouts = Timeouts.defaults();
            if (props.ttfbTimeout() != null) timeouts = timeouts.withTtfb(props.ttfbTimeout());
            if (props.idleTimeout() != null) timeouts = timeouts.withIdle(props.idleTimeout());
            if (props.totalTimeout() != null) timeouts = timeouts.withTotal(props.totalTimeout());
            builder.timeouts(timeouts);
        }
        if (props.maxSseFrameBytes() != null) builder.maxSseFrameBytes(props.maxSseFrameBytes());
        if (props.httpProxy() != null && !props.httpProxy().isBlank()) builder.httpProxy(props.httpProxy());
        ChatModel built = builder.build();
        if (props.maxRetries() <= 0) return built;
        return built.withRetry(props.maxRetries());
    }

    static ChatModel resolvePrimaryModel(
            String configured, ObjectProvider<ChatModel> primaryModel, Map<String, ChatModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            throw new IllegalStateException(
                    "No ChatModel beans found. Configure ji.models.<name>.* or declare a ChatModel @Bean.");
        }
        if (configured != null && !configured.isBlank()) {
            String key = configured.trim();
            if (candidates.containsKey(key)) return candidates.get(key);
            for (ChatModel m : candidates.values()) {
                if (ModelRegistry.canonicalKey(m.info().provider(), m.info().id())
                        .equals(key)) return m;
            }
            throw new IllegalStateException(
                    "Configured ji.agent.model '" + key + "' not found; available: " + describeModels(candidates));
        }
        if (candidates.size() == 1) return candidates.values().iterator().next();
        ChatModel primary = primaryModel.getIfUnique();
        if (primary != null) return primary;
        throw new IllegalStateException("Multiple ChatModel beans found (" + describeModels(candidates)
                + "). Set ji.agent.model=<beanName|provider/modelId> or mark one model primary.");
    }

    private static String describeModels(Map<String, ChatModel> candidates) {
        List<String> parts = new ArrayList<>(candidates.size());
        candidates.forEach((name, m) -> parts.add(name + "="
                + ModelRegistry.canonicalKey(m.info().provider(), m.info().id())));
        return String.join(", ", parts);
    }
}
