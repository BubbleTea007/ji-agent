package io.github.bubbletea007.ji.spring;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;

/**
 * Immutable Java 21 {@code record} configuration properties for {@code ji-agent}.
 *
 * @param models Named {@code ChatModel} definitions bound under {@code ji.models.<name>.*}.
 * @param agent Global singleton {@code Agent} runtime defaults and guardrails.
 * @param session Persistent session directory and working-directory overrides.
 * @param workspace Optional {@code Workspace} plugin configuration (active when {@code ji-agent} is on the classpath).
 */
@ConfigurationProperties(prefix = "ji")
public record JiProperties(
        Map<String, ModelProps> models,
        @DefaultValue AgentProps agent,
        @DefaultValue SessionProps session,
        @DefaultValue WorkspaceProps workspace) {

    public enum ModelType {
        OPENAI,
        ANTHROPIC
    }

    public enum DialectPreset {
        STANDARD,
        COMPATIBLE,
        DEEPSEEK,
        OPENROUTER;

        Models.Dialect toDialect() {
            return switch (this) {
                case STANDARD -> Models.Dialect.STANDARD;
                case COMPATIBLE -> Models.Dialect.COMPATIBLE;
                case DEEPSEEK -> Models.Dialect.DEEPSEEK;
                case OPENROUTER -> Models.Dialect.OPENROUTER;
            };
        }
    }

    public enum WorkspaceToolsMode {
        NONE,
        READ_ONLY,
        ALL
    }

    public JiProperties {
        models = models == null ? Map.of() : Map.copyOf(models);
        agent = agent == null ? AgentProps.defaults() : agent;
        session = session == null ? SessionProps.defaults() : session;
        workspace = workspace == null ? WorkspaceProps.defaults() : workspace;
    }

    /**
     * Configuration for a single named {@code ChatModel} bean.
     *
     * @param type Wire protocol family ({@code OPENAI} or {@code ANTHROPIC}).
     * @param provider Logical provider identifier used in {@code ModelRegistry} keys (e.g. {@code deepseek}).
     * @param apiKey Explicit API key; falls back to provider env var only for official OpenAI/Anthropic hosts.
     * @param baseUrl Custom endpoint base URL for proxies or OpenAI-compatible vendors.
     * @param model Provider model identifier (required).
     * @param apiMode OpenAI wire API mode ({@code CHAT_COMPLETIONS} or {@code RESPONSES}).
     * @param dialect Optional OpenAI-compatible dialect preset.
     * @param reasoning Whether the model supports reasoning/thinking blocks.
     * @param defaultMaxTokens Fallback max output tokens when not set per request.
     * @param contextWindow Model context window size in tokens.
     * @param cacheControl Enables Anthropic prompt caching headers/markers.
     * @param timeout Per-request HTTP timeout.
     * @param httpProxy Optional HTTP proxy URL (e.g. {@code http://proxy:8080}).
     * @param maxRetries Maximum stream-safe retry attempts ({@code 0} disables retries).
     * @param primary Marks this {@code ChatModel} bean as {@code @Primary}.
     */
    public record ModelProps(
            @DefaultValue("OPENAI") ModelType type,
            String provider,
            String apiKey,
            String baseUrl,
            String model,
            @DefaultValue("CHAT_COMPLETIONS") Models.ApiMode apiMode,
            DialectPreset dialect,
            Boolean reasoning,
            Integer defaultMaxTokens,
            Integer contextWindow,
            @DefaultValue("true") boolean cacheControl,
            Duration timeout,
            String httpProxy,
            @DefaultValue("0") int maxRetries,
            @DefaultValue("false") boolean primary) {
        public ModelProps {
            type = type == null ? ModelType.OPENAI : type;
            apiMode = apiMode == null ? Models.ApiMode.CHAT_COMPLETIONS : apiMode;
            if (maxRetries < 0) throw new IllegalArgumentException("ji.models.*.max-retries must be >= 0");
        }
    }

    /**
     * Session persistence overrides.
     *
     * @param cwd Working directory recorded in {@code SessionHeader}; defaults to {@code ji.workspace.path}.
     * @param dir Directory for {@code JsonlSessionStore}; when omitted, defaults to {@code <workspace>/.ji/sessions}.
     */
    public record SessionProps(String cwd, String dir) {
        static SessionProps defaults() {
            return new SessionProps(null, null);
        }
    }

    /**
     * Optional {@code Workspace} plugin settings.
     *
     * @param path Root directory of the workspace; enables auto-configuration of the {@code Workspace} bean.
     * @param tools Standard tool exposure ({@code NONE}, {@code READ_ONLY}, or {@code ALL}).
     * @param confine Confines file tools strictly inside {@code path}, blocking traversal and symlink escapes.
     * @param loadResources Discovers {@code AGENTS.md}/{@code CLAUDE.md} and {@code SKILL.md} inside {@code path}.
     */
    public record WorkspaceProps(
            String path,
            @DefaultValue("NONE") WorkspaceToolsMode tools,
            @DefaultValue("true") boolean confine,
            @DefaultValue("true") boolean loadResources) {
        public WorkspaceProps {
            tools = tools == null ? WorkspaceToolsMode.NONE : tools;
        }

        static WorkspaceProps defaults() {
            return new WorkspaceProps(null, WorkspaceToolsMode.NONE, true, true);
        }
    }

    /**
     * Singleton {@code Agent} blueprint defaults.
     *
     * @param model Target {@code ChatModel} bean name or canonical {@code provider/modelId} key.
     * @param systemPrompt Base system prompt prepended before workspace resources and tool guidelines.
     * @param thinkingLevel Default reasoning effort level.
     * @param toolExecutionMode Parallel or sequential tool batch execution.
     * @param maxTurns Maximum turns per run ({@code 0} = unlimited).
     * @param runTimeout Optional wall-clock timeout per run.
     * @param maxTotalTokens Cumulative token budget per run ({@code 0} = unlimited).
     * @param maxTokens Optional per-turn max output tokens.
     * @param temperature Optional sampling temperature.
     * @param scanToolBeans Auto-discovers singleton Spring beans declaring {@code @Tool} methods.
     */
    public record AgentProps(
            String model,
            @DefaultValue("") String systemPrompt,
            ThinkingLevel thinkingLevel,
            @DefaultValue("PARALLEL") ToolExecutionMode toolExecutionMode,
            @DefaultValue("50") int maxTurns,
            Duration runTimeout,
            @DefaultValue("0") long maxTotalTokens,
            Integer maxTokens,
            Double temperature,
            @DefaultValue("true") boolean scanToolBeans) {
        public AgentProps {
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            toolExecutionMode = toolExecutionMode == null ? ToolExecutionMode.PARALLEL : toolExecutionMode;
        }

        static AgentProps defaults() {
            return new AgentProps(
                    null, "", null, ToolExecutionMode.PARALLEL, Agent.DEFAULT_MAX_TURNS, null, 0, null, null, true);
        }
    }
}
