package io.github.bubbletea007.ji.spring;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.thread.Threading;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.context.annotation.Scope;
import org.springframework.core.env.Environment;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.core.type.AnnotatedTypeMetadata;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentEvent;
import io.github.bubbletea007.ji.core.AgentInterceptor;
import io.github.bubbletea007.ji.core.AgentPlugin;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.AgentTools;
import io.github.bubbletea007.ji.middleware.Compactor;
import io.github.bubbletea007.ji.middleware.Skill;
import io.github.bubbletea007.ji.middleware.Skills;
import io.github.bubbletea007.ji.session.SessionEvent;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

/**
 * Core lifecycle-safe Spring Boot 4 auto-configuration for {@code ji-agent}.
 *
 * <p>Consumes the named {@link ChatModel} beans registered by {@link JiModelsAutoConfiguration} and
 * the optional {@code Workspace}/{@code McpPlugin} beans registered by
 * {@link JiWorkspaceAutoConfiguration}/{@link JiMcpAutoConfiguration}, then exposes a prototype
 * {@link Agent.Builder}, a thread-safe singleton {@link Agent}, {@link ModelRegistry},
 * {@link SessionManager}, optional Micrometer {@link Observation} instrumentation, and the
 * proxy-safe annotated {@code @Tool} registrar. Intentionally does not import optional
 * {@code ji-agent}/{@code ji-mcp} types so core-only services can start without those modules.
 */
@AutoConfiguration(after = TaskExecutionAutoConfiguration.class)
@EnableConfigurationProperties(JiProperties.class)
public class JiAutoConfiguration {

    private static final Log LOG = LogFactory.getLog(JiAutoConfiguration.class);
    private static final String DISCOVERED_TOOLS_PREFIX = "ji.discoveredTools#";
    private static final String SCOPED_PROXY_CLASS = "org.springframework.aop.scope.ScopedProxyFactoryBean";

    record DiscoveredTools(String beanName, List<AgentTool<?>> tools) {}

    @Bean
    @ConditionalOnProperty(prefix = "ji.agent", name = "scan-tool-beans", havingValue = "true", matchIfMissing = true)
    static BeanDefinitionRegistryPostProcessor jiAnnotatedToolRegistrar() {
        return new AnnotatedToolRegistrar();
    }

    @Bean
    @ConditionalOnProperty(prefix = "ji.skills", name = "enabled", havingValue = "true", matchIfMissing = true)
    @ConditionalOnMissingBean
    Skills jiSkills(
            JiProperties properties,
            ResourcePatternResolver resourcePatternResolver,
            ObjectProvider<Skill.Source> skillSources,
            ObjectProvider<Skill> skillBeans) {
        JiProperties.SkillsProps cfg = properties.skills();
        Skills.Builder builder = Skills.builder()
                .disclosure(cfg.disclosure())
                .collisionPolicy(cfg.collisionPolicy())
                .slashCommands(cfg.slashCommands())
                .strictValidation(cfg.strict())
                .searchThreshold(cfg.searchThreshold())
                .onDiagnostic(d -> LOG.warn(
                        "ji-skills [" + (d.error() ? "ERROR" : "WARN") + "] " + d.source() + ": " + d.message()));
        if (cfg.maxResourceBytes() != null) {
            builder.maxResourceBytes(cfg.maxResourceBytes().toBytes());
        }
        skillSources.orderedStream().forEach(builder::source);
        skillBeans.orderedStream().forEach(builder::skill);
        if (!cfg.locations().isEmpty()) {
            builder.source(new SpringSkillSource(resourcePatternResolver, cfg.locations()));
        }
        try {
            return builder.build();
        } catch (JiException e) {
            throw new JiConfigurationException(
                    "Invalid ji.skills configuration: " + e.getMessage(),
                    "Fix the reported SKILL.md diagnostics, resolve duplicate skill names, or set ji.skills.strict=false.");
        }
    }

    @Bean
    @ConditionalOnBean(ChatModel.class)
    @ConditionalOnProperty(prefix = "ji.session.compaction", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean
    Compactor jiCompactor(
            JiProperties properties, ObjectProvider<ChatModel> primaryModel, Map<String, ChatModel> models) {
        JiProperties.CompactionProps cfg = properties.session().compaction();
        boolean compactionModelConfigured = cfg.model() != null && !cfg.model().isBlank();
        String targetModel =
                compactionModelConfigured ? cfg.model() : properties.agent().model();
        String property = compactionModelConfigured ? "ji.session.compaction.model" : "ji.agent.model";
        ChatModel summarizer = resolvePrimaryModel(targetModel, property, primaryModel, models);
        Compactor compactor = Compactor.of(summarizer, cfg.reserveTokens(), cfg.keepRecentTokens());
        return cfg.contextWindow() != null ? compactor.withContextWindow(cfg.contextWindow()) : compactor;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(ObservationRegistry.class)
    @ConditionalOnProperty(
            prefix = "ji.agent.observation",
            name = "enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class ObservationConfiguration {

        @Bean
        @ConditionalOnBean(ObservationRegistry.class)
        @ConditionalOnMissingBean(name = "jiObservationInterceptor")
        AgentInterceptor jiObservationInterceptor(ObservationRegistry registry) {
            return AgentInterceptor.aroundRun((call, next) -> Observation.createNotStarted("ji.agent.run", registry)
                            .contextualName("ji.agent.run")
                            .observe(() -> next.proceed(call)))
                    .andThen(AgentInterceptor.aroundModel((call, next) -> {
                        ModelInfo info = call.model().info();
                        return Observation.createNotStarted("ji.agent.model", registry)
                                .contextualName("ji.agent.model " + info.id())
                                .lowCardinalityKeyValue("gen_ai.system", info.provider())
                                .lowCardinalityKeyValue("gen_ai.request.model", info.id())
                                .observe(() -> next.proceed(call));
                    }))
                    .andThen(AgentInterceptor.aroundTool((call, next) -> Observation.createNotStarted(
                                    "ji.agent.tool", registry)
                            .contextualName("ji.agent.tool " + call.toolCall().name())
                            .lowCardinalityKeyValue(
                                    "ji.tool.name", call.toolCall().name())
                            .observe(() -> next.proceed(call))));
        }
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    @ConditionalOnBean(ChatModel.class)
    @ConditionalOnMissingBean
    Agent.Builder jiAgentBuilder(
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
        ChatModel model = resolvePrimaryModel(cfg.model(), "ji.agent.model", primaryModel, models);
        ChatOptions.Builder options = ChatOptions.builder();
        if (cfg.thinkingLevel() != null) options.thinkingLevel(cfg.thinkingLevel());
        if (cfg.maxTokens() != null) options.maxTokens(cfg.maxTokens());
        if (cfg.temperature() != null) options.temperature(cfg.temperature());

        List<AgentTool<?>> resolvedTools = collectToolsCheckingDuplicates(
                tools.orderedStream().toList(),
                cfg.scanToolBeans() ? discoveredTools.orderedStream().toList() : List.of());

        Agent.Builder builder = Agent.builder(model)
                .systemPrompt(cfg.systemPrompt())
                .options(options.build())
                .toolExecutionMode(cfg.toolExecutionMode())
                .maxTurns(cfg.maxTurns())
                .maxHandoffs(cfg.maxHandoffs())
                .runTimeout(cfg.runTimeout())
                .maxTotalTokens(cfg.maxTotalTokens())
                .onError(err -> LOG.warn("ji-agent observer error", err))
                .tools(resolvedTools)
                .interceptors(interceptors.orderedStream().toList())
                .plugins(plugins.orderedStream().toList());
        Executor executor =
                resolveExecutor(cfg.executorMode(), applicationTaskExecutor, allExecutors, beanFactory, environment);
        if (executor != null) builder.executor(executor);
        eventListeners.orderedStream().forEach(builder::onEvent);
        customizers.orderedStream().forEach(c -> c.customize(builder));
        return builder;
    }

    @Bean
    @ConditionalOnBean(Agent.Builder.class)
    @ConditionalOnMissingBean
    Agent jiAgent(Agent.Builder builder) {
        return builder.build();
    }

    private static List<AgentTool<?>> collectToolsCheckingDuplicates(
            List<AgentTool<?>> explicitTools, List<DiscoveredTools> discovered) {
        List<AgentTool<?>> all = new ArrayList<>(explicitTools.size());
        Set<String> seen = new LinkedHashSet<>();
        for (AgentTool<?> tool : explicitTools) {
            if (!seen.add(tool.name())) {
                throw new JiConfigurationException(
                        "Duplicate AgentTool bean name '" + tool.name() + "'.",
                        "Rename one of the conflicting AgentTool beans.");
            }
            all.add(tool);
        }
        for (DiscoveredTools group : discovered) {
            for (AgentTool<?> tool : group.tools()) {
                if (!seen.add(tool.name())) {
                    throw new JiConfigurationException(
                            "Duplicate @Tool name '" + tool.name() + "' discovered on bean '" + group.beanName() + "'.",
                            "Set an explicit unique @Tool(name = \"...\") or disable ji.agent.scan-tool-beans.");
                }
                all.add(tool);
            }
        }
        return all;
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
            ObjectProvider<SessionEvent.Listener> listeners,
            ObjectProvider<SessionManagerBuilderCustomizer> customizers) {
        SessionManager.Builder builder = SessionManager.builder(agent, store)
                .modelRegistry(modelRegistry)
                .listeners(listeners.orderedStream().toList());
        if (properties.session().maxActiveSessions() > 0) {
            builder.maxActiveSessions(properties.session().maxActiveSessions());
        }
        String cwd = properties.session().cwd();
        if (cwd == null || cwd.isBlank()) cwd = properties.workspace().path();
        if (cwd != null && !cwd.isBlank()) builder.cwd(cwd.trim());
        customizers.orderedStream().forEach(c -> c.customize(builder));
        return builder.build();
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(OnMcpServersCondition.class)
    static class MissingMcpDependencyConfiguration {

        @Configuration(proxyBeanMethods = false)
        @Conditional(AnyMissingMcpDependency.class)
        static class FailFast {
            FailFast() {
                throw JiConfigurationException.missingDependency(
                        "ji.mcp.servers.*",
                        "io.github.bubbletea007:ji-mcp (which brings io.modelcontextprotocol.sdk:mcp)",
                        "Add io.github.bubbletea007:ji-mcp to the classpath, remove ji.mcp.servers.*, or provide a custom McpPlugin bean.");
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
            String hint = "Add io.github.bubbletea007:ji-agent to the classpath, or remove " + feature + ".";
            if (sessionDir) {
                hint += " If you use a custom SessionStore, remove ji.session.dir instead.";
            }
            throw JiConfigurationException.missingDependency(
                    feature.toString(), "the optional ji-agent module (io.github.bubbletea007:ji-agent)", hint);
        }
    }

    static final class OnWorkspacePathCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isConfigured(context.getEnvironment(), "ji.workspace.path")
                    ? ConditionOutcome.match("Configured non-blank ji.workspace.path")
                    : ConditionOutcome.noMatch("ji.workspace.path is absent or blank");
        }
    }

    static final class OnSessionDirCondition extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isConfigured(context.getEnvironment(), "ji.session.dir")
                    ? ConditionOutcome.match("Configured non-blank ji.session.dir")
                    : ConditionOutcome.noMatch("ji.session.dir is absent or blank");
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
            Map<String, Object> servers = Binder.get(context.getEnvironment())
                    .bind("ji.mcp.servers", Bindable.mapOf(String.class, Object.class))
                    .orElse(Map.of());
            return servers.isEmpty()
                    ? ConditionOutcome.noMatch("No ji.mcp.servers.* entries configured")
                    : ConditionOutcome.match("Found " + servers.size() + " ji.mcp.servers.* entry(s)");
        }
    }

    /**
     * Registers lightweight {@link DiscoveredTools} factory bean definitions for eager singleton
     * beans declaring {@code @Tool} methods, preserving full AOP proxy semantics (both JDK dynamic
     * proxies and CGLIB proxies), skipping {@code @Lazy} and scoped proxies (e.g. {@code @RequestScope}),
     * and avoiding manual {@code getBean()} calls inside {@code jiAgentBuilder}.
     */
    static final class AnnotatedToolRegistrar implements BeanDefinitionRegistryPostProcessor {
        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
            if (!(registry instanceof ConfigurableListableBeanFactory beanFactory)) return;
            for (String beanName : registry.getBeanDefinitionNames()) {
                if (beanName.startsWith(DISCOVERED_TOOLS_PREFIX)
                        || beanName.startsWith("scopedTarget.")
                        || !beanFactory.containsBeanDefinition(beanName)) {
                    continue;
                }
                BeanDefinition bd = beanFactory.getBeanDefinition(beanName);
                if (bd.isAbstract()
                        || !bd.isSingleton()
                        || bd.isLazyInit()
                        || bd.getRole() == BeanDefinition.ROLE_INFRASTRUCTURE
                        || SCOPED_PROXY_CLASS.equals(bd.getBeanClassName())) {
                    continue;
                }
                Class<?> beanType = beanFactory.getType(beanName, false);
                if (beanType == null
                        || Agent.class.isAssignableFrom(beanType)
                        || Agent.Builder.class.isAssignableFrom(beanType)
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
                toolDef.getConstructorArgumentValues().addIndexedArgumentValue(0, beanName);
                toolDef.getConstructorArgumentValues().addIndexedArgumentValue(1, new RuntimeBeanReference(beanName));
                toolDef.setRole(BeanDefinition.ROLE_INFRASTRUCTURE);
                registry.registerBeanDefinition(DISCOVERED_TOOLS_PREFIX + beanName, toolDef);
            }
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {}
    }

    static DiscoveredTools discoverTools(String beanName, Object bean) {
        return new DiscoveredTools(beanName, AgentTools.discover(bean, AopUtils.getTargetClass(bean)));
    }

    static ChatModel resolvePrimaryModel(
            String configured,
            String property,
            ObjectProvider<ChatModel> primaryModel,
            Map<String, ChatModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            throw new JiConfigurationException(
                    "No ChatModel beans found.", "Configure ji.models.<name>.* or declare a ChatModel @Bean.");
        }
        if (configured != null && !configured.isBlank()) {
            String key = configured.trim();
            if (candidates.containsKey(key)) return candidates.get(key);
            for (ChatModel m : candidates.values()) {
                if (ModelRegistry.canonicalKey(m.info().provider(), m.info().id())
                        .equals(key)) return m;
            }
            throw new JiConfigurationException(
                    "Configured " + property + " '" + key + "' was not found (available: " + describeModels(candidates)
                            + ").",
                    "Set " + property + " to one of the available bean names or canonical provider/modelId keys.");
        }
        if (candidates.size() == 1) return candidates.values().iterator().next();
        ChatModel primary = primaryModel.getIfUnique();
        if (primary != null) return primary;
        throw new JiConfigurationException(
                "Multiple ChatModel beans found (" + describeModels(candidates) + ") and none is primary.",
                "Set " + property + "=<beanName|provider/modelId> or mark one model primary.");
    }

    private static String describeModels(Map<String, ChatModel> candidates) {
        List<String> parts = new ArrayList<>(candidates.size());
        candidates.forEach((name, m) -> parts.add(name + "="
                + ModelRegistry.canonicalKey(m.info().provider(), m.info().id())));
        return String.join(", ", parts);
    }

    /**
     * Resolves the executor for {@code ji.agent.executor-mode}. {@code AUTO} uses Boot's
     * {@code applicationTaskExecutor} only when {@link Threading#VIRTUAL} is active; {@code SPRING}
     * honours a unique/{@code @Primary} {@link Executor} first, then falls back to
     * {@code applicationTaskExecutor}, and otherwise fails with candidate names.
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
            return Threading.VIRTUAL.isActive(environment) ? bootExecutor : null;
        }
        Executor unique = allExecutors.getIfUnique();
        if (unique != null) return unique;
        if (bootExecutor != null) return bootExecutor;
        String[] candidates =
                BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beanFactory, Executor.class, true, false);
        String detail = candidates.length == 0
                ? "no Executor bean was found"
                : "multiple Executor beans exist and none is @Primary: " + String.join(", ", candidates);
        throw new JiConfigurationException(
                "ji.agent.executor-mode=SPRING requires an unambiguous Executor bean (" + detail + ").",
                "Define a bean named 'applicationTaskExecutor', mark one Executor @Primary, or set the executor via"
                        + " AgentBuilderCustomizer.");
    }
}
