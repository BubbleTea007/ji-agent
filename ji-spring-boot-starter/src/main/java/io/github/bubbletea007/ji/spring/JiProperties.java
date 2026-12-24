package io.github.bubbletea007.ji.spring;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.SecretRedactor;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.core.Handoff;
import io.github.bubbletea007.ji.middleware.Compactor;

/**
 * Immutable Java 21 record configuration properties for ji-agent.
 *
 * @param models Named ChatModel definitions bound under ji.models.&lt;name&gt;.*.
 * @param agent Global Agent runtime defaults and guardrails.
 * @param session Persistent session directory, working-directory, capacity, and compaction settings.
 * @param workspace Optional Workspace plugin configuration (active when ji-workspace is on the classpath).
 * @param mcp Optional declarative MCP client servers (active when ji-mcp is on the classpath).
 * @param skills Optional Agent Skills discovery and progressive disclosure settings (active when ji-skills is on the classpath).
 */
@ConfigurationProperties(prefix = "ji")
public record JiProperties(
        Map<String, ModelProps> models,
        @DefaultValue AgentProps agent,
        @DefaultValue SessionProps session,
        @DefaultValue WorkspaceProps workspace,
        @DefaultValue McpProps mcp,
        @DefaultValue SkillsProps skills) {

    public enum ModelType {
        OPENAI,
        ANTHROPIC,
        GEMINI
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

    public enum SkillsDisclosureMode {
        TOOLS,
        PROMPT_ONLY
    }

    public enum SkillsCollisionPolicy {
        FIRST_WINS,
        LAST_WINS,
        FAIL_FAST
    }

    /** Source of the executor used by Agent for async runs and parallel tool batches. */
    public enum ExecutorMode {
        /** Use Boot's applicationTaskExecutor only when virtual threads are active; otherwise core virtual threads. */
        AUTO,
        /** Require an unambiguous Spring Executor bean (unique/@Primary or applicationTaskExecutor). */
        SPRING,
        /** Always use the core virtual-thread executor. */
        VIRTUAL
    }

    public JiProperties {
        models = copyOrdered(models);
        agent = agent == null
                ? new AgentProps(
                        null,
                        "",
                        null,
                        ToolExecutionMode.PARALLEL,
                        ExecutorMode.AUTO,
                        Agent.DEFAULT_MAX_TURNS,
                        Handoff.DEFAULT_MAX_HANDOFFS,
                        null,
                        0,
                        null,
                        null,
                        true,
                        null)
                : agent;
        session = session == null ? new SessionProps(null, null, false, 0, null) : session;
        workspace = workspace == null
                ? new WorkspaceProps(null, WorkspaceToolsMode.NONE, true, true, List.of(), false)
                : workspace;
        mcp = mcp == null ? new McpProps(Map.of(), null, 20_000, false) : mcp;
        skills = skills == null
                ? new SkillsProps(
                        true,
                        List.of(),
                        SkillsDisclosureMode.TOOLS,
                        SkillsCollisionPolicy.FIRST_WINS,
                        false,
                        false,
                        null,
                        0)
                : skills;
    }

    private static <V> Map<String, V> copyOrdered(Map<String, V> source) {
        return (source == null || source.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /**
     * Configuration for a single named ChatModel bean.
     *
     * @param type Wire protocol family (OPENAI, ANTHROPIC, or GEMINI).
     * @param provider Logical provider identifier used in ModelRegistry keys (e.g. deepseek).
     * @param apiKey Explicit API key; falls back to provider env var only for official hosts.
     * @param baseUrl Custom endpoint base URL for proxies or OpenAI-compatible vendors.
     * @param model Provider model identifier (required).
     * @param apiMode Optional OpenAI wire API mode (RESPONSES default on official OpenAI; CHAT_COMPLETIONS on custom hosts).
     * @param reasoning Whether the model supports reasoning/thinking blocks.
     * @param defaultMaxTokens Fallback max output tokens when not set per request.
     * @param contextWindow Model context window size in tokens.
     * @param headers Optional static HTTP headers sent with every provider request.
     * @param extraBody Optional model-level top-level JSON request fields merged before per-request ChatOptions.extraBody.
     * @param ttfbTimeout Optional response-header (TTFB) timeout (default 60s; 0s disables).
     * @param idleTimeout Optional SSE stream idle read timeout (default 120s; 0s disables).
     * @param totalTimeout Optional end-to-end request timeout (disabled by default).
     * @param maxSseFrameBytes Optional maximum SSE line/frame buffer size (e.g. 4MB or 4194304; minimum 1KB).
     * @param httpProxy Optional HTTP proxy URL (e.g. http://proxy:8080).
     * @param maxRetries Maximum stream-safe retry attempts (0 disables retries).
     * @param primary Marks this ChatModel bean as Primary.
     */
    public record ModelProps(
            @DefaultValue("OPENAI") ModelType type,
            String provider,
            String apiKey,
            String baseUrl,
            String model,
            Models.ApiMode apiMode,
            Boolean reasoning,
            Integer defaultMaxTokens,
            Integer contextWindow,
            Map<String, String> headers,
            Map<String, Object> extraBody,
            Duration ttfbTimeout,
            Duration idleTimeout,
            Duration totalTimeout,
            DataSize maxSseFrameBytes,
            String httpProxy,
            @DefaultValue("0") int maxRetries,
            @DefaultValue("false") boolean primary) {
        public ModelProps {
            type = type == null ? ModelType.OPENAI : type;
            headers = copyOrdered(headers);
            extraBody = JsonCodec.deepCopyMap(extraBody);
            if (defaultMaxTokens != null && defaultMaxTokens <= 0) {
                throw new JiConfigurationException(
                        "ji.models.*.default-max-tokens must be > 0 (was " + defaultMaxTokens + ").",
                        "Set ji.models.<name>.default-max-tokens to a positive integer or omit it.");
            }
            if (contextWindow != null && contextWindow <= 0) {
                throw new JiConfigurationException(
                        "ji.models.*.context-window must be > 0 (was " + contextWindow + ").",
                        "Set ji.models.<name>.context-window to a positive integer or omit it.");
            }
            if (maxRetries < 0) {
                throw new JiConfigurationException(
                        "ji.models.*.max-retries must be >= 0 (was " + maxRetries + ").",
                        "Set ji.models.<name>.max-retries to 0 or a positive integer.");
            }
            if (maxSseFrameBytes != null
                    && (maxSseFrameBytes.toBytes() < 1024 || maxSseFrameBytes.toBytes() > Integer.MAX_VALUE)) {
                throw new JiConfigurationException(
                        "ji.models.*.max-sse-frame-bytes must be between 1KB and 2GB (was " + maxSseFrameBytes + ").",
                        "Set ji.models.<name>.max-sse-frame-bytes to at least 1KB (e.g. 4MB).");
            }
        }

        @Override
        public String toString() {
            return "ModelProps[type=" + type + ", provider=" + provider + ", apiKey="
                    + (apiKey == null || apiKey.isBlank() ? "null" : "***")
                    + ", baseUrl=" + SecretRedactor.redactUrl(baseUrl) + ", model=" + model + ", apiMode=" + apiMode
                    + ", reasoning=" + reasoning + ", defaultMaxTokens=" + defaultMaxTokens
                    + ", contextWindow=" + contextWindow + ", headers=" + SecretRedactor.redactStringMap(headers)
                    + ", extraBody=" + SecretRedactor.redactObjectMap(extraBody) + ", ttfbTimeout=" + ttfbTimeout
                    + ", idleTimeout=" + idleTimeout + ", totalTimeout=" + totalTimeout
                    + ", maxSseFrameBytes=" + maxSseFrameBytes + ", httpProxy=" + SecretRedactor.redactUrl(httpProxy)
                    + ", maxRetries=" + maxRetries + ", primary=" + primary + "]";
        }
    }

    /**
     * Session persistence, capacity, and compaction overrides.
     *
     * @param cwd Working directory recorded in SessionHeader; defaults to ji.workspace.path.
     * @param dir Directory for JsonlSessionStore; when omitted, defaults to workspace/.ji/sessions.
     * @param fsync Enables fsync after each JSONL append for power-loss durability (default false).
     * @param maxActiveSessions Maximum number of active in-memory sessions retained by SessionManager (0 = unlimited).
     * @param compaction Optional automatic context compaction settings.
     */
    public record SessionProps(
            String cwd,
            String dir,
            @DefaultValue("false") boolean fsync,
            @DefaultValue("0") int maxActiveSessions,
            @DefaultValue CompactionProps compaction) {
        public SessionProps {
            if (maxActiveSessions < 0) {
                throw new JiConfigurationException(
                        "ji.session.max-active-sessions must be >= 0 (was " + maxActiveSessions + ").",
                        "Set ji.session.max-active-sessions to 0 (unlimited) or a positive integer.");
            }
            compaction = compaction == null
                    ? new CompactionProps(
                            false, null, Compactor.DEFAULT_RESERVE_TOKENS, Compactor.DEFAULT_KEEP_RECENT_TOKENS, null)
                    : compaction;
        }
    }

    /**
     * Automatic non-destructive context compaction settings.
     *
     * @param enabled Enables auto-configuration of a Compactor interceptor bean.
     * @param model Optional summarizer ChatModel bean name or provider/modelId; defaults to the primary model.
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
            if (reserveTokens < 0) {
                throw new JiConfigurationException(
                        "ji.session.compaction.reserve-tokens must be >= 0 (was " + reserveTokens + ").",
                        "Set ji.session.compaction.reserve-tokens to 0 or a positive integer.");
            }
            if (keepRecentTokens < 0) {
                throw new JiConfigurationException(
                        "ji.session.compaction.keep-recent-tokens must be >= 0 (was " + keepRecentTokens + ").",
                        "Set ji.session.compaction.keep-recent-tokens to 0 or a positive integer.");
            }
            if (contextWindow != null && contextWindow <= 0) {
                throw new JiConfigurationException(
                        "ji.session.compaction.context-window must be > 0 (was " + contextWindow + ").",
                        "Set ji.session.compaction.context-window to a positive integer or omit it.");
            }
        }
    }
    /**
     * Optional declarative MCP client plugin settings (ji.mcp.*).
     *
     * @param servers Named MCP servers to connect and expose as tools on the auto-configured Agent.
     * @param prefixToolNames Whether to prefix tool names with server__; defaults to true when multiple servers are configured.
     * @param maxOutputChars Maximum characters retained per MCP tool output (default 20000).
     * @param trustAnnotations Explicit opt-in to trust remote MCP annotations for approval and scheduling decisions (default false).
     */
    public record McpProps(
            Map<String, McpServerProps> servers,
            Boolean prefixToolNames,
            @DefaultValue("20000") int maxOutputChars,
            @DefaultValue("false") boolean trustAnnotations) {
        public McpProps {
            servers = copyOrdered(servers);
            if (maxOutputChars != 0 && maxOutputChars < 32) {
                throw new JiConfigurationException(
                        "ji.mcp.max-output-chars must be 0 (unlimited) or >= 32 (was " + maxOutputChars + ").",
                        "Set ji.mcp.max-output-chars to 0 (unlimited) or at least 32.");
            }
        }
    }

    /**
     * Configuration for a single MCP server under ji.mcp.servers.&lt;name&gt;.*.
     *
     * @param transport Transport type (STDIO or HTTP); auto-inferred from url vs command when omitted.
     * @param command Executable path for STDIO servers.
     * @param args Command-line arguments for STDIO servers.
     * @param env Environment variables for STDIO servers.
     * @param url Endpoint URL for HTTP servers.
     * @param headers Static HTTP headers for HTTP servers.
     * @param timeout Request/connect timeout (default 30s).
     * @param protocol MCP wire protocol (AUTO, SESSION, or STATELESS).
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
            env = copyOrdered(env);
            headers = copyOrdered(headers);
            protocol = protocol == null ? McpProtocol.AUTO : protocol;
            if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
                throw new JiConfigurationException(
                        "ji.mcp.servers.*.timeout must be positive (was " + timeout + ").",
                        "Set ji.mcp.servers.<name>.timeout to a positive duration (e.g. 30s) or omit it.");
            }
        }

        @Override
        public String toString() {
            return "McpServerProps[transport=" + transport + ", command=" + command + ", args=" + args
                    + ", env=" + SecretRedactor.redactStringMap(env) + ", url=" + SecretRedactor.redactUrl(url)
                    + ", headers=" + SecretRedactor.redactStringMap(headers)
                    + ", timeout=" + timeout + ", protocol=" + protocol + "]";
        }
    }

    /**
     * Agent Skills discovery and progressive disclosure settings (ji.skills.*).
     *
     * @param enabled Enables unified Skills plugin auto-configuration (default true).
     * @param locations Spring resource locations to scan for SKILL.md (e.g. classpath*:skills/, file:./custom-skills/).
     * @param disclosure Progressive disclosure mode (TOOLS or PROMPT_ONLY; default TOOLS).
     * @param collisionPolicy Policy when multiple sources define the same skill name (FIRST_WINS, LAST_WINS, or FAIL_FAST).
     * @param slashCommands Enables automatic /skill:&lt;name&gt; expansion on user input (default false).
     * @param strict Fails startup on any skill parse, validation, or collision diagnostic (default false).
     * @param maxResourceBytes Maximum byte size per bundled skill resource read via read_skill_resource (minimum 1KB).
     * @param searchThreshold Switches to BM25 search_skills when visible skills exceed this count (0 disables search).
     */
    public record SkillsProps(
            @DefaultValue("true") boolean enabled,
            List<String> locations,
            @DefaultValue("TOOLS") SkillsDisclosureMode disclosure,
            @DefaultValue("FIRST_WINS") SkillsCollisionPolicy collisionPolicy,
            @DefaultValue("false") boolean slashCommands,
            @DefaultValue("false") boolean strict,
            DataSize maxResourceBytes,
            @DefaultValue("0") int searchThreshold) {
        public SkillsProps {
            locations = locations == null ? List.of() : List.copyOf(locations);
            disclosure = disclosure == null ? SkillsDisclosureMode.TOOLS : disclosure;
            collisionPolicy = collisionPolicy == null ? SkillsCollisionPolicy.FIRST_WINS : collisionPolicy;
            if (maxResourceBytes != null && maxResourceBytes.toBytes() < 1024) {
                throw new JiConfigurationException(
                        "ji.skills.max-resource-bytes must be >= 1KB (was " + maxResourceBytes + ").",
                        "Set ji.skills.max-resource-bytes to at least 1KB (e.g. 256KB).");
            }
            if (searchThreshold < 0) {
                throw new JiConfigurationException(
                        "ji.skills.search-threshold must be >= 0 (was " + searchThreshold + ").",
                        "Set ji.skills.search-threshold to 0 (inline catalog) or a positive integer.");
            }
        }
    }

    /**
     * Optional Workspace plugin settings.
     *
     * @param path Root directory of the workspace; enables auto-configuration of the Workspace bean.
     * @param tools Standard tool exposure (NONE, READ_ONLY, or ALL); defaults to NONE.
     * @param confine Confines file tools strictly inside path, blocking traversal and symlink escapes.
     * @param loadResources Discovers AGENTS.md/CLAUDE.md and .agents/skills inside path.
     * @param bashEnvAllowlist Optional sensitive environment variable names explicitly allowed through to bash.
     * @param inheritFullBashEnv Opts out of default secret environment scrubbing for bash (default false).
     */
    public record WorkspaceProps(
            String path,
            @DefaultValue("NONE") WorkspaceToolsMode tools,
            @DefaultValue("true") boolean confine,
            @DefaultValue("true") boolean loadResources,
            List<String> bashEnvAllowlist,
            @DefaultValue("false") boolean inheritFullBashEnv) {
        public WorkspaceProps {
            tools = tools == null ? WorkspaceToolsMode.NONE : tools;
            bashEnvAllowlist = bashEnvAllowlist == null ? List.of() : List.copyOf(bashEnvAllowlist);
        }
    }

    /**
     * Micrometer Observation instrumentation settings ({@code ji.agent.observation.*}).
     *
     * @param enabled Enables auto-configuration of the Micrometer Observation interceptor (default true).
     */
    public record ObservationProps(@DefaultValue("true") boolean enabled) {}

    /**
     * Agent blueprint defaults.
     *
     * @param model Target ChatModel bean name or canonical provider/modelId key.
     * @param systemPrompt Base system prompt prepended before workspace resources and tool guidelines.
     * @param thinkingLevel Default reasoning effort level.
     * @param toolExecutionMode Parallel or sequential tool batch execution.
     * @param executorMode Executor selection policy (AUTO, SPRING, or VIRTUAL).
     * @param maxTurns Maximum turns per run (0 = unlimited).
     * @param maxHandoffs Maximum specialist handoff hops per run (0 = unlimited).
     * @param runTimeout Optional wall-clock timeout per run.
     * @param maxTotalTokens Cumulative token budget per run (0 = unlimited).
     * @param maxTokens Optional per-turn max output tokens.
     * @param temperature Optional sampling temperature.
     * @param scanToolBeans Auto-discovers singleton Spring beans declaring Tool methods.
     * @param observation Micrometer Observation instrumentation settings.
     */
    public record AgentProps(
            String model,
            @DefaultValue("") String systemPrompt,
            ThinkingLevel thinkingLevel,
            @DefaultValue("PARALLEL") ToolExecutionMode toolExecutionMode,
            @DefaultValue("AUTO") ExecutorMode executorMode,
            @DefaultValue("50") int maxTurns,
            @DefaultValue("10") int maxHandoffs,
            Duration runTimeout,
            @DefaultValue("0") long maxTotalTokens,
            Integer maxTokens,
            Double temperature,
            @DefaultValue("true") boolean scanToolBeans,
            @DefaultValue ObservationProps observation) {
        public AgentProps {
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            toolExecutionMode = toolExecutionMode == null ? ToolExecutionMode.PARALLEL : toolExecutionMode;
            executorMode = executorMode == null ? ExecutorMode.AUTO : executorMode;
            observation = observation == null ? new ObservationProps(true) : observation;
            if (maxTurns < 0) {
                throw new JiConfigurationException(
                        "ji.agent.max-turns must be >= 0 (was " + maxTurns + ").",
                        "Set ji.agent.max-turns to 0 (unlimited) or a positive integer.");
            }
            if (maxHandoffs < 0) {
                throw new JiConfigurationException(
                        "ji.agent.max-handoffs must be >= 0 (was " + maxHandoffs + ").",
                        "Set ji.agent.max-handoffs to 0 (unlimited) or a positive integer.");
            }
            if (runTimeout != null && (runTimeout.isZero() || runTimeout.isNegative())) {
                throw new JiConfigurationException(
                        "ji.agent.run-timeout must be positive (was " + runTimeout + ").",
                        "Set ji.agent.run-timeout to a positive duration (e.g. 60s) or omit it.");
            }
            if (maxTokens != null && maxTokens <= 0) {
                throw new JiConfigurationException(
                        "ji.agent.max-tokens must be > 0 (was " + maxTokens + ").",
                        "Set ji.agent.max-tokens to a positive integer or omit it.");
            }
            if (maxTotalTokens < 0) {
                throw new JiConfigurationException(
                        "ji.agent.max-total-tokens must be >= 0 (was " + maxTotalTokens + ").",
                        "Set ji.agent.max-total-tokens to 0 (unlimited) or a positive integer.");
            }
        }
    }
}
