package io.github.bubbletea007.ji.spring;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.Agent.ToolExecutionMode;
import io.github.bubbletea007.ji.core.Compactor;
import io.github.bubbletea007.ji.core.Handoff;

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

    /** Source of the executor used by {@code Agent} for async runs and parallel tool batches. */
    public enum ExecutorMode {
        /** Use Boot's applicationTaskExecutor only when virtual threads are enabled; otherwise core virtual threads. */
        AUTO,
        /** Require an unambiguous Spring Executor bean (applicationTaskExecutor, or unique/@Primary). */
        SPRING,
        /** Always use the core virtual-thread executor. */
        VIRTUAL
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
     * @param apiMode Optional OpenAI wire API mode ({@code RESPONSES} default on official OpenAI host; {@code CHAT_COMPLETIONS} default on custom/compatible hosts).
     * @param reasoning Whether the model supports reasoning/thinking blocks.
     * @param defaultMaxTokens Fallback max output tokens when not set per request.
     * @param contextWindow Model context window size in tokens.
     * @param headers Optional static HTTP headers sent with every provider request.
     * @param extraBody Optional model-level top-level JSON request fields merged before per-request {@code ChatOptions.extraBody}.
     * @param ttfbTimeout Optional response-header (TTFB) timeout (default 60s; {@code 0s} disables).
     * @param idleTimeout Optional SSE stream idle read timeout (default 120s; {@code 0s} disables).
     * @param totalTimeout Optional end-to-end request timeout (disabled by default).
     * @param maxSseFrameBytes Optional maximum SSE line/frame buffer size in bytes (default 4 MiB).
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
            Models.ApiMode apiMode,
            Boolean reasoning,
            Integer defaultMaxTokens,
            Integer contextWindow,
            Map<String, String> headers,
            Map<String, Object> extraBody,
            Duration ttfbTimeout,
            Duration idleTimeout,
            Duration totalTimeout,
            Integer maxSseFrameBytes,
            String httpProxy,
            @DefaultValue("0") int maxRetries,
            @DefaultValue("false") boolean primary) {
        public ModelProps {
            type = type == null ? ModelType.OPENAI : type;
            headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            extraBody = JsonCodec.deepCopyMap(extraBody);
            if (maxRetries < 0) throw new IllegalArgumentException("ji.models.*.max-retries must be >= 0");
            if (maxSseFrameBytes != null && maxSseFrameBytes < 1024) {
                throw new IllegalArgumentException("ji.models.*.max-sse-frame-bytes must be >= 1024");
            }
        }

        @Override
        public String toString() {
            return "ModelProps[type=" + type + ", provider=" + provider + ", apiKey="
                    + (apiKey == null || apiKey.isBlank() ? "null" : "***")
                    + ", baseUrl=" + baseUrl + ", model=" + model + ", apiMode=" + apiMode
                    + ", reasoning=" + reasoning + ", defaultMaxTokens=" + defaultMaxTokens
                    + ", contextWindow=" + contextWindow + ", headers=" + redactStringMap(headers)
                    + ", extraBody=" + redactObjectMap(extraBody) + ", ttfbTimeout=" + ttfbTimeout
                    + ", idleTimeout=" + idleTimeout + ", totalTimeout=" + totalTimeout
                    + ", maxSseFrameBytes=" + maxSseFrameBytes + ", httpProxy=" + httpProxy
                    + ", maxRetries=" + maxRetries + ", primary=" + primary + "]";
        }
    }

    /**
     * Session persistence and compaction overrides.
     *
     * @param cwd Working directory recorded in {@code SessionHeader}; defaults to {@code ji.workspace.path}.
     * @param dir Directory for {@code JsonlSessionStore}; when omitted, defaults to {@code <workspace>/.ji/sessions}.
     * @param fsync Enables {@code fsync} after each JSONL append for power-loss durability (default {@code false}).
     * @param compaction Optional automatic context compaction settings ({@link Compactor}).
     */
    public record SessionProps(
            String cwd,
            String dir,
            @DefaultValue("false") boolean fsync,
            @DefaultValue CompactionProps compaction) {
        public SessionProps {
            compaction = compaction == null ? CompactionProps.defaults() : compaction;
        }

        static SessionProps defaults() {
            return new SessionProps(null, null, false, CompactionProps.defaults());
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
     * @param trustAnnotations Explicit opt-in to trust remote MCP annotations for approval and scheduling decisions (default {@code false}).
     */
    public record McpProps(
            Map<String, McpServerProps> servers,
            Boolean prefixToolNames,
            @DefaultValue("20000") int maxOutputChars,
            @DefaultValue("false") boolean trustAnnotations) {
        public McpProps {
            servers = servers == null ? Map.of() : Map.copyOf(servers);
            if (maxOutputChars < 0) throw new IllegalArgumentException("ji.mcp.max-output-chars must be >= 0");
        }

        static McpProps defaults() {
            return new McpProps(Map.of(), null, 20_000, false);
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

        @Override
        public String toString() {
            return "McpServerProps[transport=" + transport + ", command=" + command + ", args=" + args
                    + ", env=" + redactStringMap(env) + ", url=" + url + ", headers=" + redactStringMap(headers)
                    + ", timeout=" + timeout + ", protocol=" + protocol + "]";
        }
    }

    /**
     * Optional {@code Workspace} plugin settings.
     *
     * @param path Root directory of the workspace; enables auto-configuration of the {@code Workspace} bean.
     * @param tools Standard tool exposure ({@code NONE}, {@code READ_ONLY}, or {@code ALL}); defaults to {@code NONE}.
     * @param confine Confines file tools strictly inside {@code path}, blocking traversal and symlink escapes.
     * @param loadResources Discovers {@code AGENTS.md}/{@code CLAUDE.md} and {@code SKILL.md} inside {@code path}.
     * @param bashEnvAllowlist Optional sensitive environment variable names explicitly allowed through to {@code bash}.
     * @param inheritFullBashEnv Opts out of default secret environment scrubbing for {@code bash} (default {@code false}).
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

        static WorkspaceProps defaults() {
            return new WorkspaceProps(null, WorkspaceToolsMode.NONE, true, true, List.of(), false);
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
     * @param maxHandoffs Maximum specialist handoff hops per run ({@code 0} = unlimited).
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
            @DefaultValue("AUTO") ExecutorMode executorMode,
            @DefaultValue("50") int maxTurns,
            @DefaultValue("10") int maxHandoffs,
            Duration runTimeout,
            @DefaultValue("0") long maxTotalTokens,
            Integer maxTokens,
            Double temperature,
            @DefaultValue("true") boolean scanToolBeans) {
        public AgentProps {
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            toolExecutionMode = toolExecutionMode == null ? ToolExecutionMode.PARALLEL : toolExecutionMode;
            executorMode = executorMode == null ? ExecutorMode.AUTO : executorMode;
            if (maxTurns < 0) throw new IllegalArgumentException("ji.agent.max-turns must be >= 0");
            if (maxHandoffs < 0) throw new IllegalArgumentException("ji.agent.max-handoffs must be >= 0");
            if (maxTotalTokens < 0) throw new IllegalArgumentException("ji.agent.max-total-tokens must be >= 0");
        }

        static AgentProps defaults() {
            return new AgentProps(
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
                    true);
        }
    }

    private static Map<String, String> redactStringMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(k, isSensitiveKey(k) ? "***" : v));
        return Collections.unmodifiableMap(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> redactObjectMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> {
            if (isSensitiveKey(k)) {
                out.put(k, "***");
            } else if (v instanceof Map<?, ?> nested) {
                out.put(k, redactObjectMap((Map<String, Object>) nested));
            } else {
                out.put(k, v);
            }
        });
        return Collections.unmodifiableMap(out);
    }

    private static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String k = key.toLowerCase(Locale.ROOT);
        return k.contains("authorization")
                || k.contains("api_key")
                || k.contains("api-key")
                || k.contains("apikey")
                || k.contains("token")
                || k.contains("secret")
                || k.contains("password")
                || k.contains("passwd")
                || k.contains("cookie")
                || k.contains("credential")
                || k.contains("private_key")
                || k.contains("private-key");
    }
}
