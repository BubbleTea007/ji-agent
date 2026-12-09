package io.github.bubbletea007.ji.spring;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.session.Compactor;

/**
 * Immutable Java 21 {@code record} configuration properties for {@code ji-agent}.
 *
 * @param models Named {@code ChatModel} definitions bound under {@code ji.models.<name>.*}.
 * @param agent Global singleton {@code Agent} runtime defaults and guardrails.
 * @param session Persistent session directory, working-directory, and compaction settings.
 * @param workspace Optional {@code Workspace} plugin configuration (active when {@code ji-agent} is on the classpath).
 * @param mcp Optional declarative MCP client servers (active when {@code ji-agent} and MCP SDK are on the classpath).
 */
@ConfigurationProperties(prefix = "ji")
public record JiProperties(
        Map<String, ModelProps> models,
        @DefaultValue AgentProps agent,
        @DefaultValue SessionProps session,
        @DefaultValue WorkspaceProps workspace,
        @DefaultValue McpProps mcp) {

    public enum ModelType {
        OPENAI,
        ANTHROPIC,
        GEMINI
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

    public enum McpTransport {
        STDIO,
        HTTP
    }

    public enum McpProtocol {
        AUTO,
        SESSION,
        STATELESS
    }

    public JiProperties {
        models = models == null ? Map.of() : Map.copyOf(models);
        agent = agent == null ? AgentProps.defaults() : agent;
        session = session == null ? SessionProps.defaults() : session;
        workspace = workspace == null ? WorkspaceProps.defaults() : workspace;
        mcp = mcp == null ? McpProps.defaults() : mcp;
    }

    /**
     * Configuration for a single named {@code ChatModel} bean.
     *
     * @param type Wire protocol family ({@code OPENAI}, {@code ANTHROPIC}, or {@code GEMINI}).
     * @param provider Logical provider identifier used in {@code ModelRegistry} keys (e.g. {@code deepseek}).
     * @param apiKey Explicit API key; falls back to provider env var only for official OpenAI/Anthropic/Gemini hosts.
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
     * Session persistence and compaction overrides.
     *
     * @param cwd Working directory recorded in {@code SessionHeader}; defaults to {@code ji.workspace.path}.
     * @param dir Directory for {@code JsonlSessionStore}; when omitted, defaults to {@code <workspace>/.ji/sessions}.
     * @param compaction Optional automatic context compaction settings ({@link Compactor}).
     */
    public record SessionProps(
            String cwd, String dir, @DefaultValue CompactionProps compaction) {
        public SessionProps {
            compaction = compaction == null ? CompactionProps.defaults() : compaction;
        }

        static SessionProps defaults() {
            return new SessionProps(null, null, CompactionProps.defaults());
        }
    }

    /**
     * Automatic non-destructive context compaction settings ({@link Compactor}).
     *
     * @param enabled Enables auto-configuration of a {@link Compactor} interceptor bean.
     * @param model Optional summarizer {@code ChatModel} bean name or {@code provider/modelId}; defaults to the primary model.
     * @param reserveTokens Tokens reserved below the context window before triggering compaction.
     * @param keepRecentTokens Approximate token budget of recent turns preserved verbatim.
     * @param contextWindow Optional context window override in tokens.
     */
    public record CompactionProps(
            @DefaultValue("false") boolean enabled,
            String model,
            @DefaultValue("16384") int reserveTokens,
            @DefaultValue("20000") int keepRecentTokens,
            Integer contextWindow) {
        public CompactionProps {
            if (reserveTokens < 0)
                throw new IllegalArgumentException("ji.session.compaction.reserve-tokens must be >= 0");
            if (keepRecentTokens < 0) {
                throw new IllegalArgumentException("ji.session.compaction.keep-recent-tokens must be >= 0");
            }
        }

        static CompactionProps defaults() {
            return new CompactionProps(
                    false, null, Compactor.DEFAULT_RESERVE_TOKENS, Compactor.DEFAULT_KEEP_RECENT_TOKENS, null);
        }
    }

    /**
     * Optional declarative MCP client plugin settings ({@code ji.mcp.*}).
     *
     * @param servers Named MCP servers to connect and expose as tools on the auto-configured {@link Agent}.
     * @param prefixToolNames Whether to prefix tool names with {@code <server>__}; defaults to {@code true} when multiple servers are configured.
     * @param maxOutputChars Maximum characters retained per MCP tool output (default {@code 20000}).
     */
    public record McpProps(
            Map<String, McpServerProps> servers,
            Boolean prefixToolNames,
            @DefaultValue("20000") int maxOutputChars) {
        public McpProps {
            servers = servers == null ? Map.of() : Map.copyOf(servers);
        }

        static McpProps defaults() {
            return new McpProps(Map.of(), null, 20_000);
        }
    }

    /**
     * Configuration for a single MCP server under {@code ji.mcp.servers.<name>.*}.
     *
     * @param transport Transport type ({@code STDIO} or {@code HTTP}); auto-inferred from {@code url} vs {@code command} when omitted.
     * @param command Executable path for {@code STDIO} servers.
     * @param args Command-line arguments for {@code STDIO} servers.
     * @param env Environment variables for {@code STDIO} servers.
     * @param url Endpoint URL for {@code HTTP} servers.
     * @param headers Static HTTP headers for {@code HTTP} servers.
     * @param timeout Request/connect timeout (default 30s).
     * @param protocol MCP wire protocol ({@code AUTO}, {@code SESSION}, or {@code STATELESS}).
     */
    public record McpServerProps(
            McpTransport transport,
            String command,
            List<String> args,
            Map<String, String> env,
            String url,
            Map<String, String> headers,
            Duration timeout,
            @DefaultValue("AUTO") McpProtocol protocol) {
        public McpServerProps {
            args = args == null ? List.of() : List.copyOf(args);
            env = env == null ? Map.of() : Map.copyOf(env);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            protocol = protocol == null ? McpProtocol.AUTO : protocol;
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
