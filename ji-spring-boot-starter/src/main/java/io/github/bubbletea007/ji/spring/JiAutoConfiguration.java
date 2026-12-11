package io.github.bubbletea007.ji.spring;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.AgentTools;
import io.github.bubbletea007.ji.core.Compactor;
import io.github.bubbletea007.ji.session.SessionEvent;
import io.github.bubbletea007.ji.session.SessionInterceptor;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Core lifecycle-safe Spring Boot 4 auto-configuration for {@code ji-agent}.
 *
 * <p>Consumes the named {@link ChatModel} beans registered by {@link JiModelsAutoConfiguration} and
 * the optional {@code Workspace}/{@code McpPlugin} beans registered by
 * {@link JiWorkspaceAutoConfiguration}/{@link JiMcpAutoConfiguration}, then exposes a thread-safe
 * singleton {@link Agent}, {@link ModelRegistry}, {@link SessionManager}, and the annotated
 * {@code @Tool} registrar. It intentionally does not import optional {@code ji-agent}/{@code ji.mcp}
 * types so core-only services can start without those modules.
 */
@AutoConfiguration(after = TaskExecutionAutoConfiguration.class)
@EnableConfigurationProperties(JiProperties.class)
@Import(JiAutoConfiguration.CoreConfiguration.class)
public class JiAutoConfiguration {

    private static final String DISCOVERED_TOOLS_PREFIX = "ji.discoveredTools#";

    record DiscoveredTools(List<AgentTool<?>> tools) {}

    @Configuration(proxyBeanMethods = false)
    @Import({MissingMcpDependencyConfiguration.class, MissingWorkspaceDependencyConfiguration.class})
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
                ObjectProvider<AgentBuilderCustomizer> customizers,
                @Qualifier(TaskExecutionAutoConfiguration.APPLICATION_TASK_EXECUTOR_BEAN_NAME)
                        ObjectProvider<Executor> applicationTaskExecutor,
                ObjectProvider<Executor> allExecutors,
                ListableBeanFactory beanFactory,
                Environment environment) {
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
            Executor executor = resolveExecutor(
                    cfg.executorMode(), applicationTaskExecutor, allExecutors, beanFactory, environment);
            if (executor != null) builder.executor(executor);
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
    @Conditional(OnMcpServersCondition.class)
    static class MissingMcpDependencyConfiguration {

        @Configuration(proxyBeanMethods = false)
        @Conditional(AnyMissingMcpDependency.class)
        static class FailFast {
            FailFast() {
                throw new JiConfigurationException(
                        "ji.mcp.servers.*",
                        "both io.modelcontextprotocol.sdk:mcp and io.github.bubbletea007:ji-agent",
                        "Add the optional MCP client SDK and ji-agent to the classpath.");
            }
        }

        static final class AnyMissingMcpDependency extends AnyNestedCondition {
            AnyMissingMcpDependency() {
                super(ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN);
            }

            @ConditionalOnMissingClass("io.github.bubbletea007.ji.mcp.McpPlugin")
            static final class MissingMcpPlugin {}

            @ConditionalOnMissingClass("io.modelcontextprotocol.client.McpClient")
            static final class MissingMcpClient {}
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("io.github.bubbletea007.ji.agent.Workspace")
    @Conditional(OnWorkspaceOrSessionDirCondition.class)
    static class MissingWorkspaceDependencyConfiguration {
        MissingWorkspaceDependencyConfiguration(Environment environment) {
            boolean workspacePath = isConfigured(environment, "ji.workspace.path");
            boolean sessionDir = isConfigured(environment, "ji.session.dir");
            StringBuilder feature = new StringBuilder();
            if (workspacePath) feature.append("ji.workspace.path");
            if (workspacePath && sessionDir) feature.append(" and ");
            if (sessionDir) feature.append("ji.session.dir");
            String hint = "Add io.github.bubbletea007:ji-agent to the classpath.";
            if (sessionDir) {
                hint += " If you use a custom SessionStore, remove ji.session.dir instead.";
            }
            throw new JiConfigurationException(
                    feature.toString(), "the optional ji-agent module (io.github.bubbletea007:ji-agent)", hint);
        }
    }

    static final class OnWorkspaceOrSessionDirCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            boolean workspacePath = isConfigured(context.getEnvironment(), "ji.workspace.path");
            boolean sessionDir = isConfigured(context.getEnvironment(), "ji.session.dir");
            return workspacePath || sessionDir
                    ? ConditionOutcome.match("Configured ji.workspace.path or ji.session.dir")
                    : ConditionOutcome.noMatch("Neither ji.workspace.path nor ji.session.dir is configured");
        }
    }

    private static boolean isConfigured(Environment environment, String key) {
        String value = environment.getProperty(key);
        return value != null && !value.isBlank();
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

    /**
     * Resolves the executor for {@code ji.agent.executor-mode}. {@code AUTO} only uses Boot's
     * {@code applicationTaskExecutor} when virtual threads are enabled; it never falls back to an
     * arbitrary user Executor (which may be a bounded platform pool). {@code SPRING} explicitly
     * accepts the Boot bean, then the unique/primary Executor, and otherwise fails with candidates.
     */
    static Executor resolveExecutor(
            JiProperties.ExecutorMode configured,
            ObjectProvider<Executor> applicationTaskExecutor,
            ObjectProvider<Executor> allExecutors,
            ListableBeanFactory beanFactory,
            Environment environment) {
        JiProperties.ExecutorMode mode = configured == null ? JiProperties.ExecutorMode.AUTO : configured;
        if (mode == JiProperties.ExecutorMode.VIRTUAL) return null;
        Executor bootExecutor = applicationTaskExecutor.getIfUnique();
        if (mode == JiProperties.ExecutorMode.AUTO) {
            boolean virtualThreads = environment.getProperty("spring.threads.virtual.enabled", Boolean.class, false);
            return virtualThreads ? bootExecutor : null;
        }
        if (bootExecutor != null) return bootExecutor;
        Executor unique = allExecutors.getIfUnique();
        if (unique != null) return unique;
        String[] candidates =
                BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beanFactory, Executor.class, true, false);
        String detail = candidates.length == 0
                ? "no Executor bean was found"
                : "multiple Executor beans exist and none is @Primary: " + String.join(", ", candidates);
        throw new IllegalStateException("ji.agent.executor-mode=SPRING requires an unambiguous Executor bean ("
                + detail
                + "). Define a bean named 'applicationTaskExecutor', mark one Executor @Primary, or set the "
                + "executor via AgentBuilderCustomizer.");
    }
}
