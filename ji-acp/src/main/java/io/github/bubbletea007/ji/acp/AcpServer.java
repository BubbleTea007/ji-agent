package io.github.bubbletea007.ji.acp;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelRegistry;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ThinkingLevel;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentStream;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Agent Client Protocol (ACP v1) JSON-RPC 2.0 server exposing any {@link Agent},
 * {@link SessionManager}, or custom {@link AcpSessionFactory} to ACP-compatible IDEs (Zed,
 * JetBrains, etc.) over NDJSON stdio or custom streams.
 */
public final class AcpServer {

    /** Handler invoked when an ACP client submits a matching {@code /<command>} prompt. */
    @FunctionalInterface
    public interface SlashCommandHandler {
        /** Executes the command and returns an optional confirmation message to stream back to the IDE. */
        String execute(AgentSession session, String arguments);
    }

    record SlashCommand(String name, String description, String inputHint, SlashCommandHandler handler) {}

    private final String name;
    private final String version;
    private final String title;
    private final SessionManager sessionManager;
    private final AcpSessionFactory sessionFactory;
    private final ModelRegistry modelRegistry;
    private final boolean loadSessionSupported;
    private final boolean exposeThinkingLevels;
    private final Function<Approval.Handler, Approval> approvalPolicy;
    private final Map<String, SlashCommand> commands;

    private AcpServer(Builder b) {
        this.name = b.name;
        this.version = b.version;
        this.title = b.title;
        this.sessionManager = b.sessionManager;
        this.sessionFactory = b.sessionFactory;
        this.modelRegistry = b.modelRegistry != null
                ? b.modelRegistry
                : (b.sessionManager != null ? b.sessionManager.modelRegistry() : null);
        this.loadSessionSupported = b.loadSessionSupported;
        this.exposeThinkingLevels = b.exposeThinkingLevels;
        this.approvalPolicy = b.approvalPolicy;
        this.commands = Collections.unmodifiableMap(new LinkedHashMap<>(b.commands));
    }

    public static AcpServer of(Agent agent) {
        return builder(agent).build();
    }

    public static AcpServer of(SessionManager sessionManager) {
        return builder(sessionManager).build();
    }

    public static Builder builder(Agent agent) {
        Objects.requireNonNull(agent, "agent");
        return new Builder(null, ctx -> agent.newSession(), false);
    }

    /**
     * Creates a builder backed by a shared {@link SessionManager}. For multi-workspace IDEs where
     * each {@code session/new} needs workspace-specific tools/resources bound to the client's
     * {@code cwd}, prefer {@link #builder(AcpSessionFactory)}.
     */
    public static Builder builder(SessionManager sessionManager) {
        Objects.requireNonNull(sessionManager, "sessionManager");
        return new Builder(sessionManager, null, true);
    }

    public static Builder builder(AcpSessionFactory sessionFactory) {
        Objects.requireNonNull(sessionFactory, "sessionFactory");
        return new Builder(null, sessionFactory, true);
    }

    /**
     * Serves ACP v1 over standard input/output file descriptors until EOF. Uses raw OS
     * {@link FileDescriptor#in} and {@link FileDescriptor#out} so protocol frames remain isolated
     * from {@code System.out} redirection.
     */
    public void serveStdio() throws IOException {
        serve(new FileInputStream(FileDescriptor.in), new FileOutputStream(FileDescriptor.out));
    }

    /** Serves ACP v1 over arbitrary NDJSON streams (ideal for custom transports and tests). */
    public void serve(InputStream in, OutputStream out) throws IOException {
        try (Connection connection = new Connection(this, in, out)) {
            connection.run();
        }
    }

    public static final class Builder {
        private final SessionManager sessionManager;
        private final AcpSessionFactory sessionFactory;
        private String name = "ji-agent";
        private String version = defaultVersion();
        private String title = "ji-agent";
        private ModelRegistry modelRegistry;
        private boolean loadSessionSupported;
        private boolean exposeThinkingLevels = true;
        private Function<Approval.Handler, Approval> approvalPolicy;
        private final Map<String, SlashCommand> commands = new LinkedHashMap<>();

        private Builder(SessionManager sessionManager, AcpSessionFactory sessionFactory, boolean loadSessionSupported) {
            this.sessionManager = sessionManager;
            this.sessionFactory = sessionFactory;
            this.loadSessionSupported = loadSessionSupported;
            this.commands.put(
                    "clear",
                    new SlashCommand(
                            "clear",
                            "Clear conversation history for this session",
                            null,
                            (session, ignored) ->
                                    session.reset() ? "Session history cleared." : "Session clear was vetoed."));
        }

        public Builder name(String name) {
            this.name = Objects.requireNonNull(name, "name");
            return this;
        }

        public Builder version(String version) {
            this.version = Objects.requireNonNull(version, "version");
            return this;
        }

        public Builder title(String title) {
            this.title = title;
            return this;
        }

        public Builder modelRegistry(ModelRegistry modelRegistry) {
            this.modelRegistry = modelRegistry;
            return this;
        }

        public Builder loadSessionSupported(boolean supported) {
            this.loadSessionSupported = supported;
            return this;
        }

        public Builder exposeThinkingLevels(boolean expose) {
            this.exposeThinkingLevels = expose;
            return this;
        }

        /**
         * Attaches an ACP {@code session/request_permission}-backed {@link Approval} interceptor to
         * every prompt turn (e.g. {@code handler -> Approval.builder(handler).forDestructive().build()}).
         */
        public Builder approval(Function<Approval.Handler, Approval> approvalPolicy) {
            this.approvalPolicy = approvalPolicy;
            return this;
        }

        /** Registers a native ACP slash command advertised via {@code available_commands_update}. */
        public Builder command(String name, String description, SlashCommandHandler handler) {
            return command(name, description, null, handler);
        }

        public Builder command(String name, String description, String inputHint, SlashCommandHandler handler) {
            String normalized = Objects.requireNonNull(name, "name").trim();
            if (normalized.startsWith("/")) normalized = normalized.substring(1).trim();
            if (normalized.isEmpty()) throw new IllegalArgumentException("command name must not be blank");
            Objects.requireNonNull(handler, "handler");
            commands.put(
                    normalized,
                    new SlashCommand(normalized, description == null ? "" : description, inputHint, handler));
            return this;
        }

        public AcpServer build() {
            return new AcpServer(this);
        }

        public void serveStdio() throws IOException {
            build().serveStdio();
        }

        public void serve(InputStream in, OutputStream out) throws IOException {
            build().serve(in, out);
        }

        private static String defaultVersion() {
            Package pkg = AcpServer.class.getPackage();
            String v = pkg != null ? pkg.getImplementationVersion() : null;
            return (v == null || v.isBlank()) ? "dev" : v;
        }
    }

    private static final class Connection implements AutoCloseable {
        private record ManagedSession(
                AgentSession session,
                AgentSession.Subscription stateSub,
                AtomicBoolean promptInFlight,
                AtomicReference<CancellationToken> activeCancel) {}

        private final AcpServer server;
        private final AcpRpc rpc;
        private final AcpClient client;
        private final Approval approvalInterceptor;
        private final ConcurrentHashMap<String, ManagedSession> sessions = new ConcurrentHashMap<>();
        private final AtomicBoolean initialized = new AtomicBoolean();

        Connection(AcpServer server, InputStream in, OutputStream out) {
            this.server = server;
            this.rpc = new AcpRpc(in, out);
            this.client = new AcpClient(rpc);
            this.approvalInterceptor =
                    server.approvalPolicy != null ? server.approvalPolicy.apply(client.approvalHandler()) : null;
        }

        void run() throws IOException {
            rpc.serveLoop(this::handleRequest, this::handleNotification, this::prepareRequest);
        }

        private void prepareRequest(Object id, String method, Map<String, Object> params) {
            if (!"session/prompt".equals(method) || !initialized.get()) return;
            String sessionId = AcpCodec.str(params.get("sessionId"));
            if (sessionId == null || sessionId.isBlank()) return;
            ManagedSession managed = sessions.get(sessionId);
            if (managed == null) return;
            if (!managed.promptInFlight().compareAndSet(false, true)) {
                throw new AcpRpc.RpcException(
                        AcpRpc.ERR_INVALID_REQUEST, "Another prompt is already in flight for session: " + sessionId);
            }
            managed.activeCancel().set(new CancellationToken());
        }

        private Object handleRequest(String method, Map<String, Object> params) {
            if ("initialize".equals(method)) {
                return handleInitialize(params);
            }
            if (!initialized.get()) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_REQUEST, "ACP connection is not initialized");
            }
            return switch (method) {
                case "session/new" -> handleSessionNew(params);
                case "session/load" -> handleSessionLoad(params);
                case "session/list" -> handleSessionList(params);
                case "session/close" -> handleSessionClose(params);
                case "session/delete" -> handleSessionDelete(params);
                case "session/prompt" -> handleSessionPrompt(params);
                case "session/set_config_option" -> handleSetConfigOption(params);
                default -> throw new AcpRpc.RpcException(AcpRpc.ERR_METHOD_NOT_FOUND, "Unknown method: " + method);
            };
        }

        private void handleNotification(String method, Map<String, Object> params) {
            if ("session/cancel".equals(method)) {
                String sessionId = AcpCodec.str(params.get("sessionId"));
                ManagedSession managed = sessionId != null ? sessions.get(sessionId) : null;
                if (managed != null) {
                    CancellationToken token = managed.activeCancel().get();
                    Thread.ofVirtual().name("ji-acp-cancel").start(() -> {
                        if (token != null) token.cancel();
                        managed.session().abort();
                    });
                }
            }
        }

        private Map<String, Object> handleInitialize(Map<String, Object> params) {
            if (!(params.get("protocolVersion") instanceof Number)) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "protocolVersion must be an integer");
            }
            Map<String, Object> rawClientCaps =
                    params.get("clientCapabilities") instanceof Map<?, ?> m ? AcpRpc.toStringKeyMap(m) : Map.of();
            Map<String, Object> rawClientInfo =
                    params.get("clientInfo") instanceof Map<?, ?> m ? AcpRpc.toStringKeyMap(m) : Map.of();
            client.updateInitialized(
                    AcpCodec.decodeClientCapabilities(rawClientCaps), AcpCodec.decodeClientInfo(rawClientInfo));
            initialized.set(true);

            Map<String, Object> sessionCaps = JsonCodec.obj(
                    "close", Map.of(),
                    "list", server.sessionManager != null ? Map.of() : null,
                    "delete", server.sessionManager != null ? Map.of() : null);
            return JsonCodec.obj(
                    "protocolVersion",
                    AcpCodec.PROTOCOL_VERSION,
                    "agentCapabilities",
                    JsonCodec.obj(
                            "loadSession",
                            server.loadSessionSupported,
                            "promptCapabilities",
                            JsonCodec.obj("image", true, "audio", false, "embeddedContext", true),
                            "mcpCapabilities",
                            JsonCodec.obj("http", false, "sse", false),
                            "sessionCapabilities",
                            sessionCaps),
                    "agentInfo",
                    JsonCodec.obj("name", server.name, "version", server.version, "title", server.title),
                    "authMethods",
                    List.of());
        }

        private Map<String, Object> handleSessionNew(Map<String, Object> params) {
            String cwd = requireString(params, "cwd");
            List<String> additionalDirs = AcpCodec.decodeStringList(params.get("additionalDirectories"));
            List<AcpClient.McpServerSpec> mcpServers = AcpCodec.decodeMcpServers(params.get("mcpServers"));

            AgentSession session;
            if (server.sessionManager != null) {
                session = server.sessionManager.open(null, cwd);
            } else {
                session = server.sessionFactory.open(
                        new AcpSessionFactory.Context(null, cwd, additionalDirs, mcpServers, client));
                if (session == null) {
                    throw new AcpRpc.RpcException(AcpRpc.ERR_INTERNAL, "Session factory returned null");
                }
            }
            registerSession(session);
            sendAvailableCommands(session.id());

            List<Map<String, Object>> configOptions =
                    AcpCodec.buildConfigOptions(session, server.modelRegistry, server.exposeThinkingLevels);
            return JsonCodec.obj(
                    "sessionId", session.id(), "configOptions", configOptions.isEmpty() ? null : configOptions);
        }

        private Map<String, Object> handleSessionLoad(Map<String, Object> params) {
            if (!server.loadSessionSupported) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_METHOD_NOT_FOUND, "session/load is not supported");
            }
            String sessionId = requireString(params, "sessionId");
            String cwd = requireString(params, "cwd");
            List<String> additionalDirs = AcpCodec.decodeStringList(params.get("additionalDirectories"));
            List<AcpClient.McpServerSpec> mcpServers = AcpCodec.decodeMcpServers(params.get("mcpServers"));

            ManagedSession managed = sessions.get(sessionId);
            if (managed == null) {
                AgentSession opened;
                if (server.sessionManager != null) {
                    opened = server.sessionManager
                            .openExisting(sessionId)
                            .orElseThrow(() -> new AcpRpc.RpcException(
                                    AcpRpc.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sessionId));
                } else {
                    opened = server.sessionFactory.open(
                            new AcpSessionFactory.Context(sessionId, cwd, additionalDirs, mcpServers, client));
                    if (opened == null) {
                        throw new AcpRpc.RpcException(AcpRpc.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sessionId);
                    }
                }
                ManagedSession candidate = wrapManaged(opened);
                ManagedSession existing = sessions.putIfAbsent(sessionId, candidate);
                if (existing != null) {
                    candidate.stateSub().close();
                    opened.close();
                    managed = existing;
                } else {
                    managed = candidate;
                }
            }
            AgentSession session = managed.session();

            // Per ACP v1 spec, replay persisted history via session/update BEFORE returning LoadSessionResponse.
            AcpCodec.replayHistory(session.messages(), session.agent(), update -> sendUpdate(sessionId, update));
            sendAvailableCommands(sessionId);

            List<Map<String, Object>> configOptions =
                    AcpCodec.buildConfigOptions(session, server.modelRegistry, server.exposeThinkingLevels);
            return JsonCodec.obj("configOptions", configOptions.isEmpty() ? null : configOptions);
        }

        private Map<String, Object> handleSessionList(Map<String, Object> params) {
            if (server.sessionManager == null) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_METHOD_NOT_FOUND, "session/list is not supported");
            }
            String filterCwd = AcpCodec.str(params.get("cwd"));
            record Row(Instant updatedAt, Map<String, Object> item) {}
            List<Row> rows = new ArrayList<>();
            for (String id : server.sessionManager.listIds()) {
                Optional<SessionHeader> header = server.sessionManager.header(id);
                String cwd = header.map(SessionHeader::cwd).orElse("");
                if (filterCwd != null && !filterCwd.isBlank() && !filterCwd.equals(cwd)) continue;
                Instant updatedAt = resolveUpdatedAt(id, header);
                rows.add(new Row(
                        updatedAt,
                        JsonCodec.obj(
                                "sessionId",
                                id,
                                "cwd",
                                cwd,
                                "title",
                                header.map(SessionHeader::title).orElse(null),
                                "updatedAt",
                                updatedAt != null ? updatedAt.toString() : null)));
            }
            rows.sort(Comparator.comparing(Row::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())));
            return Map.of("sessions", rows.stream().map(Row::item).toList());
        }

        private Instant resolveUpdatedAt(String sessionId, Optional<SessionHeader> header) {
            return server.sessionManager
                    .lastUpdatedAt(sessionId)
                    .orElseGet(() -> header.map(SessionHeader::timestamp).orElse(null));
        }

        private Map<String, Object> handleSessionClose(Map<String, Object> params) {
            String sessionId = requireString(params, "sessionId");
            ManagedSession removed = sessions.remove(sessionId);
            if (removed == null) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sessionId);
            }
            closeManaged(sessionId, removed);
            return Map.of();
        }

        private Map<String, Object> handleSessionDelete(Map<String, Object> params) {
            if (server.sessionManager == null) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_METHOD_NOT_FOUND, "session/delete is not supported");
            }
            String sessionId = requireString(params, "sessionId");
            ManagedSession removed = sessions.remove(sessionId);
            if (removed != null) {
                CancellationToken active = removed.activeCancel().get();
                if (active != null) active.cancel();
                removed.stateSub().close();
                client.clearSession(sessionId);
            }
            server.sessionManager.delete(sessionId);
            return Map.of();
        }

        private Map<String, Object> handleSessionPrompt(Map<String, Object> params) {
            String sessionId = requireString(params, "sessionId");
            ManagedSession managed = sessions.get(sessionId);
            if (managed == null) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sessionId);
            }
            if (!(params.get("prompt") instanceof List<?> rawPrompt)) {
                releasePromptReservation(managed);
                throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "prompt must be an array");
            }
            List<Content> content = AcpCodec.decodePromptBlocks(rawPrompt);
            if (content.isEmpty()) {
                releasePromptReservation(managed);
                throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "prompt contains no supported content blocks");
            }
            CancellationToken promptCancel = managed.activeCancel().get();
            if (promptCancel == null) {
                if (!managed.promptInFlight().compareAndSet(false, true)) {
                    throw new AcpRpc.RpcException(
                            AcpRpc.ERR_INVALID_REQUEST,
                            "Another prompt is already in flight for session: " + sessionId);
                }
                promptCancel = new CancellationToken();
                managed.activeCancel().set(promptCancel);
            }

            AgentSession session = managed.session();
            try {
                if (tryHandleSlashCommand(sessionId, session, content)) {
                    return Map.of("stopReason", "end_turn");
                }
                AgentStream stream = session.stream(List.of(Message.user(content)))
                        .cancellation(promptCancel)
                        .onEvent(event -> {
                            Map<String, Object> update = AcpCodec.encodeEventUpdate(event, session.agent());
                            if (update != null) sendUpdate(sessionId, update);
                        });
                if (approvalInterceptor != null) {
                    stream.interceptor(approvalInterceptor);
                }

                AgentResponse response = stream.complete();
                int contextWindow = session.model().info().contextWindow();
                long usedTokens = AcpCodec.lastTurnContextTokens(response.newMessages());
                if (usedTokens <= 0) usedTokens = response.usage().totalTokens();
                if (usedTokens > 0 && contextWindow > 0) {
                    sendUpdate(sessionId, AcpCodec.usageUpdate(usedTokens, contextWindow));
                }
                if (response.stopReason() == StopReason.ABORTED) {
                    return Map.of("stopReason", "cancelled");
                }
                if (response.stopReason() == StopReason.ERROR) {
                    throw new AcpRpc.RpcException(
                            AcpRpc.ERR_INTERNAL, response.errorMessage().orElse("Model execution failed"));
                }
                return Map.of("stopReason", AcpCodec.encodeStopReason(response.stopReason()));
            } catch (JiException e) {
                if (e.code() == JiException.Code.ABORTED) {
                    return Map.of("stopReason", "cancelled");
                }
                throw new AcpRpc.RpcException(AcpRpc.ERR_INTERNAL, e.getMessage());
            } finally {
                managed.activeCancel().compareAndSet(promptCancel, null);
                managed.promptInFlight().set(false);
            }
        }

        private Map<String, Object> handleSetConfigOption(Map<String, Object> params) {
            String sessionId = requireString(params, "sessionId");
            String configId = requireString(params, "configId");
            String value = requireString(params, "value");
            ManagedSession managed = sessions.get(sessionId);
            if (managed == null) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sessionId);
            }

            AgentSession session = managed.session();
            switch (configId) {
                case AcpCodec.CONFIG_MODEL -> {
                    if (server.modelRegistry == null) {
                        throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "Model switching is not configured");
                    }
                    ChatModel target = server.modelRegistry
                            .find(value)
                            .orElseThrow(() ->
                                    new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "Unknown model: " + value));
                    session.setModel(target);
                }
                case AcpCodec.CONFIG_THOUGHT_LEVEL -> {
                    if (!server.exposeThinkingLevels) {
                        throw new AcpRpc.RpcException(
                                AcpRpc.ERR_INVALID_PARAMS, "Thinking level switching is not enabled");
                    }
                    try {
                        session.setThinkingLevel(ThinkingLevel.from(value));
                    } catch (IllegalArgumentException e) {
                        throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, e.getMessage());
                    }
                }
                default -> throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "Unknown configId: " + configId);
            }

            List<Map<String, Object>> configOptions =
                    AcpCodec.buildConfigOptions(session, server.modelRegistry, server.exposeThinkingLevels);
            return Map.of("configOptions", configOptions);
        }

        private static void releasePromptReservation(ManagedSession managed) {
            managed.activeCancel().set(null);
            managed.promptInFlight().set(false);
        }

        private void registerSession(AgentSession session) {
            ManagedSession prev = sessions.put(session.id(), wrapManaged(session));
            if (prev != null && prev.session() != session) closeManaged(session.id(), prev);
        }

        private ManagedSession wrapManaged(AgentSession session) {
            String id = session.id();
            AgentSession.Subscription stateSub = session.onStateChange((prev, curr) -> {
                if (!Objects.equals(prev.model(), curr.model()) || prev.thinkingLevel() != curr.thinkingLevel()) {
                    List<Map<String, Object>> opts =
                            AcpCodec.buildConfigOptions(session, server.modelRegistry, server.exposeThinkingLevels);
                    if (!opts.isEmpty()) sendUpdate(id, AcpCodec.configOptionUpdate(opts));
                }
            });
            return new ManagedSession(session, stateSub, new AtomicBoolean(), new AtomicReference<>());
        }

        private void closeManaged(String sessionId, ManagedSession managed) {
            managed.stateSub().close();
            client.clearSession(sessionId);
            managed.session().close();
        }

        private void sendAvailableCommands(String sessionId) {
            if (!server.commands.isEmpty()) {
                sendUpdate(sessionId, AcpCodec.availableCommandsUpdate(List.copyOf(server.commands.values())));
            }
        }

        private boolean tryHandleSlashCommand(String sessionId, AgentSession session, List<Content> content) {
            if (server.commands.isEmpty() || content.size() != 1 || !(content.getFirst() instanceof Content.Text t)) {
                return false;
            }
            String trimmed = t.text().trim();
            if (!trimmed.startsWith("/") || trimmed.length() < 2) return false;
            int space = trimmed.indexOf(' ');
            String cmdName = space > 0 ? trimmed.substring(1, space) : trimmed.substring(1);
            SlashCommand cmd = server.commands.get(cmdName);
            if (cmd == null) return false;
            String args = space > 0 ? trimmed.substring(space + 1).trim() : "";
            String reply = cmd.handler().execute(session, args);
            if (reply != null && !reply.isEmpty()) {
                sendUpdate(sessionId, AcpCodec.textChunkUpdate("agent_message_chunk", reply));
            }
            return true;
        }

        private void sendUpdate(String sessionId, Map<String, Object> update) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("sessionId", sessionId);
            params.put("update", update);
            rpc.sendNotification("session/update", params);
        }

        private static String requireString(Map<String, Object> params, String key) {
            String v = AcpCodec.str(params.get(key));
            if (v == null || v.isBlank()) {
                throw new AcpRpc.RpcException(AcpRpc.ERR_INVALID_PARAMS, "Missing required string parameter: " + key);
            }
            return v;
        }

        @Override
        public void close() {
            for (String id : List.copyOf(sessions.keySet())) {
                ManagedSession removed = sessions.remove(id);
                if (removed != null) closeManaged(id, removed);
            }
            rpc.close();
        }
    }
}
