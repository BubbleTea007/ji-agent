package io.github.bubbletea007.ji.spring;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Package-private Spring Boot conditions shared across {@code ji-spring-boot-starter} auto-configurations. */
final class JiConditions {
    private JiConditions() {}

    static boolean isConfigured(Environment environment, String key) {
        String value = environment.getProperty(key);
        return value != null && !value.isBlank();
    }

    static final class OnWorkspacePath extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isConfigured(context.getEnvironment(), "ji.workspace.path")
                    ? ConditionOutcome.match("Configured non-blank ji.workspace.path")
                    : ConditionOutcome.noMatch("ji.workspace.path is absent or blank");
        }
    }

    static final class OnWorkspaceOrSessionDir extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            boolean workspacePath = isConfigured(context.getEnvironment(), "ji.workspace.path");
            boolean sessionDir = isConfigured(context.getEnvironment(), "ji.session.dir");
            return workspacePath || sessionDir
                    ? ConditionOutcome.match("Configured ji.workspace.path or ji.session.dir")
                    : ConditionOutcome.noMatch("Neither ji.workspace.path nor ji.session.dir is configured");
        }
    }

    static final class OnSkillsLocations extends SpringBootCondition {
        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            List<String> locations = Binder.get(context.getEnvironment())
                    .bind("ji.skills.locations", Bindable.listOf(String.class))
                    .orElse(List.of());
            boolean hasAny = locations.stream().anyMatch(s -> s != null && !s.isBlank());
            return hasAny
                    ? ConditionOutcome.match("Configured ji.skills.locations")
                    : ConditionOutcome.noMatch("No ji.skills.locations configured");
        }
    }

    static final class OnMcpServers extends SpringBootCondition {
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

    static final class OnMcpServersOrCustomizers extends AnyNestedCondition {
        OnMcpServersOrCustomizers() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @Conditional(OnMcpServers.class)
        static final class HasServers {}

        @ConditionalOnBean(McpPluginBuilderCustomizer.class)
        static final class HasCustomizers {}
    }
}
