package io.github.bubbletea007.ji.spring;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.support.ResourcePatternResolver;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.skills.Skill;
import io.github.bubbletea007.ji.skills.SkillSources;
import io.github.bubbletea007.ji.skills.Skills;

/** Auto-configures the optional {@code ji-skills} Agent Skills plugin and Spring resource discovery. */
@AutoConfiguration(before = JiAutoConfiguration.class)
@ConditionalOnClass(name = "io.github.bubbletea007.ji.skills.Skills")
@EnableConfigurationProperties(JiProperties.class)
public class JiSkillsAutoConfiguration {
    private static final Log LOG = LogFactory.getLog(JiSkillsAutoConfiguration.class);

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @Conditional(JiAutoConfiguration.OnWorkspacePathCondition.class)
    @ConditionalOnProperty(prefix = "ji.skills", name = "enabled", havingValue = "true", matchIfMissing = true)
    Skill.Source jiWorkspaceSkillSource(JiProperties properties) {
        if (!properties.workspace().loadResources()) {
            return () -> Skill.LoadResult.EMPTY;
        }
        try {
            return SkillSources.workspace(Path.of(properties.workspace().path().trim()));
        } catch (InvalidPathException e) {
            throw new JiConfigurationException(
                    "Invalid ji.workspace.path '" + properties.workspace().path() + "': " + e.getMessage(),
                    "Set ji.workspace.path to a valid filesystem directory path.");
        }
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
        Skills.DisclosureMode disclosure = switch (cfg.disclosure()) {
            case TOOLS -> Skills.DisclosureMode.TOOLS;
            case PROMPT_ONLY -> Skills.DisclosureMode.PROMPT_ONLY;
        };
        Skills.CollisionPolicy collision = switch (cfg.collisionPolicy()) {
            case FIRST_WINS -> Skills.CollisionPolicy.FIRST_WINS;
            case LAST_WINS -> Skills.CollisionPolicy.LAST_WINS;
            case FAIL_FAST -> Skills.CollisionPolicy.FAIL_FAST;
        };
        Skills.Builder builder = Skills.builder()
                .disclosure(disclosure)
                .collisionPolicy(collision)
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
}
