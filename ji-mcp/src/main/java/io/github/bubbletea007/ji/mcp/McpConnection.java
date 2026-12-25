package io.github.bubbletea007.ji.mcp;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.SecretRedactor;
import io.github.bubbletea007.ji.core.AgentTool;

/**
 * SDK-owned abstraction over one MCP server connection, completely hiding the underlying MCP client
 * SDK and enabling custom transports or unit tests.
 */
public interface McpConnection extends AutoCloseable {

    /** MCP wire protocol selection. */
    enum Protocol {
        /** Try standard {@code initialize} first; fall back to stateless {@code 2026-07-28} on protocol rejection. */
        AUTO,
        /** Standard session-based MCP ({@code initialize} handshake: 2025-11-25 and earlier). */
        SESSION,
        /** Stateless MCP {@code 2026-07-28} ({@code server/discover}, zero handshake). */
        STATELESS
    }

    sealed interface ServerConfig permits ServerConfig.Stdio, ServerConfig.Http {
        Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

        String name();

        Duration timeout();

        Protocol protocol();

        record Stdio(
                String name,
                String command,
                List<String> args,
                Map<String, String> env,
                Duration timeout,
                Protocol protocol)
                implements ServerConfig {
            public Stdio {
                if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
                if (command == null || command.isBlank()) {
                    throw new IllegalArgumentException("command must not be blank");
                }
                args = args == null ? List.of() : List.copyOf(args);
                env = env == null ? Map.of() : Map.copyOf(env);
                timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
                if (timeout.isZero() || timeout.isNegative()) {
                    throw new IllegalArgumentException("timeout must be positive");
                }
                protocol = protocol == null ? Protocol.AUTO : protocol;
            }

            public static Stdio of(String name, String command, String... args) {
                return new Stdio(name, command, List.of(args), Map.of(), DEFAULT_TIMEOUT, Protocol.AUTO);
            }

            public Stdio withEnv(Map<String, String> env) {
                return new Stdio(name, command, args, env, timeout, protocol);
            }

            public Stdio withTimeout(Duration timeout) {
                return new Stdio(name, command, args, env, timeout, protocol);
            }

            public Stdio withProtocol(Protocol protocol) {
                return new Stdio(name, command, args, env, timeout, protocol);
            }

            public Stdio stateless() {
                return withProtocol(Protocol.STATELESS);
            }

            @Override
            public String toString() {
                return "Stdio[name=" + name + ", command=" + command + ", args=" + args + ", env="
                        + SecretRedactor.redactStringMap(env) + ", timeout=" + timeout + ", protocol=" + protocol + "]";
            }
        }

        record Http(
                String name,
                String url,
                Map<String, String> headers,
                Supplier<Map<String, String>> headerSupplier,
                Duration timeout,
                Protocol protocol)
                implements ServerConfig {
            public Http {
                if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
                if (url == null || url.isBlank()) throw new IllegalArgumentException("url must not be blank");
                URI parsed;
                try {
                    parsed = URI.create(url.trim());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Invalid MCP HTTP url: " + SecretRedactor.redactUrl(url), e);
                }
                String scheme = parsed.getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)
                        || parsed.getHost() == null
                        || parsed.getHost().isBlank()) {
                    throw new IllegalArgumentException(
                            "MCP HTTP url must use http/https with a host: " + SecretRedactor.redactUrl(url));
                }
                headers = headers == null ? Map.of() : Map.copyOf(headers);
                timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
                if (timeout.isZero() || timeout.isNegative()) {
                    throw new IllegalArgumentException("timeout must be positive");
                }
                protocol = protocol == null ? Protocol.AUTO : protocol;
            }

            public static Http of(String name, String url) {
                return new Http(name, url, Map.of(), null, DEFAULT_TIMEOUT, Protocol.AUTO);
            }

            public static Http withBearerToken(String name, String url, Supplier<String> tokenSupplier) {
                Objects.requireNonNull(tokenSupplier, "tokenSupplier");
                return new Http(
                        name,
                        url,
                        Map.of(),
                        () -> {
                            String t = tokenSupplier.get();
                            return t == null || t.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + t);
                        },
                        DEFAULT_TIMEOUT,
                        Protocol.AUTO);
            }

            public Http withHeaders(Map<String, String> headers) {
                return new Http(name, url, headers, headerSupplier, timeout, protocol);
            }

            public Http withHeaderSupplier(Supplier<Map<String, String>> headerSupplier) {
                return new Http(name, url, headers, headerSupplier, timeout, protocol);
            }

            public Http withTimeout(Duration timeout) {
                return new Http(name, url, headers, headerSupplier, timeout, protocol);
            }

            public Http withProtocol(Protocol protocol) {
                return new Http(name, url, headers, headerSupplier, timeout, protocol);
            }

            public Http stateless() {
                return withProtocol(Protocol.STATELESS);
            }

            @Override
            public String toString() {
                return "Http[name=" + name + ", url=" + SecretRedactor.redactUrl(url) + ", headers="
                        + SecretRedactor.redactStringMap(headers) + ", headerSupplier="
                        + (headerSupplier != null ? "<present>" : "null") + ", timeout=" + timeout + ", protocol="
                        + protocol + "]";
            }
        }
    }

    record ToolDef(
            String name,
            String description,
            Schema inputSchema,
            AgentTool.Annotations annotations,
            Schema outputSchema) {
        /** Official MCP specification default annotations when omitted by a server. */
        public static final AgentTool.Annotations DEFAULT_ANNOTATIONS = AgentTool.Annotations.UNTRUSTED;

        public ToolDef {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
            description = description == null ? "" : description;
            inputSchema = inputSchema == null ? Schema.object().build() : inputSchema;
            annotations = annotations == null ? DEFAULT_ANNOTATIONS : annotations;
        }

        public ToolDef(String name, String description, Schema inputSchema) {
            this(name, description, inputSchema, DEFAULT_ANNOTATIONS, null);
        }

        public ToolDef(String name, String description, Schema inputSchema, AgentTool.Annotations annotations) {
            this(name, description, inputSchema, annotations, null);
        }
    }

    record CallResult(List<Content> content, Map<String, Object> structuredContent, boolean isError) {
        public CallResult {
            content = content == null ? List.of() : List.copyOf(content);
            structuredContent = structuredContent == null ? null : JsonCodec.immutableMap(structuredContent);
        }

        public static CallResult text(String text) {
            return new CallResult(List.of(Content.text(text == null ? "" : text)), null, false);
        }

        public static CallResult error(String message) {
            return new CallResult(List.of(Content.text(message == null ? "MCP tool error" : message)), null, true);
        }
    }

    static McpConnection connect(ServerConfig config) {
        return SdkMcpConnection.connect(config, CancellationToken.none());
    }

    static McpConnection connect(ServerConfig config, CancellationToken signal) {
        return SdkMcpConnection.connect(config, signal);
    }

    String serverName();

    List<ToolDef> listTools();

    default List<ToolDef> listTools(CancellationToken signal) {
        if (signal != null) signal.throwIfCancelled();
        return listTools();
    }

    CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal);

    @Override
    default void close() {}
}
