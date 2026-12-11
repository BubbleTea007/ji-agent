package io.github.bubbletea007.ji.mcp;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.AgentTool;

/**
 * SDK-owned abstraction over one MCP server connection, completely hiding the underlying MCP client
 * SDK and enabling custom transports or unit tests.
 */
public interface McpConnection extends AutoCloseable {

    /** MCP wire protocol selection. */
    enum Protocol {
        /** Try standard {@code initialize} first; fall back to stateless {@code 2026-07-28} if rejected. */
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
                Objects.requireNonNull(name, "name");
                Objects.requireNonNull(command, "command");
                args = args == null ? List.of() : List.copyOf(args);
                env = env == null ? Map.of() : Map.copyOf(env);
                timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
                protocol = protocol == null ? Protocol.AUTO : protocol;
            }

            public Stdio(String name, String command, List<String> args, Map<String, String> env, Duration timeout) {
                this(name, command, args, env, timeout, Protocol.AUTO);
            }

            public static Stdio of(String name, String command, String... args) {
                return new Stdio(name, command, List.of(args), Map.of(), DEFAULT_TIMEOUT, Protocol.AUTO);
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
                        + redactSensitiveMap(env) + ", timeout=" + timeout + ", protocol=" + protocol + "]";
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
                Objects.requireNonNull(name, "name");
                Objects.requireNonNull(url, "url");
                headers = headers == null ? Map.of() : Map.copyOf(headers);
                timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
                protocol = protocol == null ? Protocol.AUTO : protocol;
            }

            public Http(
                    String name,
                    String url,
                    Map<String, String> headers,
                    Supplier<Map<String, String>> headerSupplier,
                    Duration timeout) {
                this(name, url, headers, headerSupplier, timeout, Protocol.AUTO);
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

            public Http withProtocol(Protocol protocol) {
                return new Http(name, url, headers, headerSupplier, timeout, protocol);
            }

            public Http stateless() {
                return withProtocol(Protocol.STATELESS);
            }

            @Override
            public String toString() {
                return "Http[name=" + name + ", url=" + url + ", headers=" + redactSensitiveMap(headers)
                        + ", headerSupplier=" + (headerSupplier != null ? "<present>" : "null")
                        + ", timeout=" + timeout + ", protocol=" + protocol + "]";
            }
        }

        private static Map<String, String> redactSensitiveMap(Map<String, String> raw) {
            if (raw == null || raw.isEmpty()) return Map.of();
            Map<String, String> out = new LinkedHashMap<>(raw.size());
            raw.forEach((k, v) -> out.put(k, isSensitiveKey(k) ? "***" : v));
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

    record ToolDef(String name, String description, Schema inputSchema, AgentTool.Annotations annotations) {
        /** Official MCP specification default annotations when omitted by a server. */
        public static final AgentTool.Annotations DEFAULT_ANNOTATIONS =
                new AgentTool.Annotations(false, true, false, true);

        public ToolDef {
            Objects.requireNonNull(name, "name");
            description = description == null ? "" : description;
            inputSchema = inputSchema == null ? Schema.object().build() : inputSchema;
            annotations = annotations == null ? DEFAULT_ANNOTATIONS : annotations;
        }

        public ToolDef(String name, String description, Schema inputSchema) {
            this(name, description, inputSchema, DEFAULT_ANNOTATIONS);
        }
    }

    record CallResult(List<Content> content, Map<String, Object> structuredContent, boolean isError) {
        public CallResult {
            content = content == null ? List.of() : List.copyOf(content);
            structuredContent = structuredContent == null
                    ? null
                    : Collections.unmodifiableMap(new LinkedHashMap<>(structuredContent));
        }

        public static CallResult text(String text) {
            return new CallResult(List.of(Content.text(text == null ? "" : text)), null, false);
        }

        public static CallResult error(String message) {
            return new CallResult(List.of(Content.text(message == null ? "MCP tool error" : message)), null, true);
        }
    }

    static McpConnection connect(ServerConfig config) {
        return SdkMcpConnection.connect(config);
    }

    String serverName();

    List<ToolDef> listTools();

    CallResult callTool(String toolName, Map<String, Object> arguments, CancellationToken signal);

    @Override
    default void close() {}
}
