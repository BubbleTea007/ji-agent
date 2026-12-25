package io.github.bubbletea007.ji.acp;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.SecretRedactor;
import io.github.bubbletea007.ji.core.Approval;

/**
 * Outbound handle to the connected ACP client (IDE/editor), exposing negotiated client
 * capabilities, native {@code session/request_permission} human-in-the-loop approval, and optional
 * ACP v1 client filesystem calls ({@code fs/read_text_file}, {@code fs/write_text_file}).
 */
public final class AcpClient {

    /** Identification metadata reported by the ACP client during {@code initialize}. */
    public record ClientInfo(String name, String version, String title) {}

    /** Capabilities advertised by the ACP client during {@code initialize}. */
    public record Capabilities(boolean readTextFile, boolean writeTextFile, boolean terminal) {
        public static final Capabilities EMPTY = new Capabilities(false, false, false);
    }

    /** MCP server descriptor passed by the ACP client in {@code session/new} and {@code session/load}. */
    public sealed interface McpServerSpec permits McpServerSpec.Stdio, McpServerSpec.Http {
        String name();

        record Stdio(String name, String command, List<String> args, Map<String, String> env) implements McpServerSpec {
            public Stdio {
                Objects.requireNonNull(name, "name");
                args = args == null ? List.of() : List.copyOf(args);
                env = env == null ? Map.of() : Map.copyOf(env);
            }

            @Override
            public String toString() {
                return "Stdio[name=" + name + ", command=" + command + ", args=" + args + ", env="
                        + SecretRedactor.redactStringMap(env) + "]";
            }
        }

        record Http(String type, String name, String url, Map<String, String> headers) implements McpServerSpec {
            public Http {
                type = type == null || type.isBlank() ? "http" : type;
                Objects.requireNonNull(name, "name");
                headers = headers == null ? Map.of() : Map.copyOf(headers);
            }

            @Override
            public String toString() {
                return "Http[type=" + type + ", name=" + name + ", url=" + SecretRedactor.redactUrl(url) + ", headers="
                        + SecretRedactor.redactStringMap(headers) + "]";
            }
        }
    }

    /** Standard ACP v1 permission option kinds. */
    public enum PermissionKind {
        ALLOW_ONCE("allow_once"),
        ALLOW_ALWAYS("allow_always"),
        REJECT_ONCE("reject_once"),
        REJECT_ALWAYS("reject_always");

        private final String wire;

        PermissionKind(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** Permission choice presented to the user by the ACP client UI. */
    public record PermissionOption(String optionId, String name, PermissionKind kind) {
        public PermissionOption {
            Objects.requireNonNull(optionId, "optionId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
        }
    }

    /** Result returned by the client for a {@code session/request_permission} call. */
    public sealed interface PermissionOutcome permits PermissionOutcome.Selected, PermissionOutcome.Cancelled {
        record Selected(String optionId) implements PermissionOutcome {
            public Selected {
                Objects.requireNonNull(optionId, "optionId");
            }
        }

        record Cancelled() implements PermissionOutcome {}
    }

    /** Priority levels for ACP v1 {@code plan} checklist entries. */
    public enum PlanPriority {
        HIGH("high"),
        MEDIUM("medium"),
        LOW("low");

        private final String wire;

        PlanPriority(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** Execution status for ACP v1 {@code plan} checklist entries. */
    public enum PlanStatus {
        PENDING("pending"),
        IN_PROGRESS("in_progress"),
        COMPLETED("completed");

        private final String wire;

        PlanStatus(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** Single task entry published via ACP v1 {@code session/update} ({@code plan}). */
    public record PlanEntry(String content, PlanPriority priority, PlanStatus status) {
        public PlanEntry {
            Objects.requireNonNull(content, "content");
            priority = priority == null ? PlanPriority.MEDIUM : priority;
            status = status == null ? PlanStatus.PENDING : status;
        }

        public static PlanEntry pending(String content) {
            return new PlanEntry(content, PlanPriority.MEDIUM, PlanStatus.PENDING);
        }

        public static PlanEntry inProgress(String content) {
            return new PlanEntry(content, PlanPriority.MEDIUM, PlanStatus.IN_PROGRESS);
        }

        public static PlanEntry completed(String content) {
            return new PlanEntry(content, PlanPriority.MEDIUM, PlanStatus.COMPLETED);
        }
    }

    private static final List<PermissionOption> DEFAULT_OPTIONS = List.of(
            new PermissionOption("allow_once", "Allow once", PermissionKind.ALLOW_ONCE),
            new PermissionOption("allow_always", "Always allow", PermissionKind.ALLOW_ALWAYS),
            new PermissionOption("reject_once", "Reject once", PermissionKind.REJECT_ONCE),
            new PermissionOption("reject_always", "Always reject", PermissionKind.REJECT_ALWAYS));

    private final AcpRpc rpc;
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Boolean>> rememberedDecisions =
            new ConcurrentHashMap<>();
    private volatile Capabilities capabilities = Capabilities.EMPTY;
    private volatile ClientInfo clientInfo;

    AcpClient(AcpRpc rpc) {
        this.rpc = Objects.requireNonNull(rpc, "rpc");
    }

    void updateInitialized(Capabilities capabilities, ClientInfo clientInfo) {
        this.capabilities = capabilities == null ? Capabilities.EMPTY : capabilities;
        this.clientInfo = clientInfo;
    }

    void clearSession(String sessionId) {
        if (sessionId != null) rememberedDecisions.remove(sessionId);
    }

    public Capabilities capabilities() {
        return capabilities;
    }

    public Optional<ClientInfo> clientInfo() {
        return Optional.ofNullable(clientInfo);
    }

    /**
     * Returns an {@link Approval.Handler} backed by ACP's {@code session/request_permission}
     * prompt, with scoped per-session caching for {@code allow_always} and {@code reject_always}
     * (parameter-scoped for shell commands, file/URL targets, and destructive/open-world tools).
     */
    public Approval.Handler approvalHandler() {
        return (request, cancellation) -> {
            CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
            cancel.throwIfCancelled();

            String sessionId = request.sessionId();
            if (sessionId == null || sessionId.isBlank()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "ACP session/request_permission requires a non-blank sessionId");
            }
            String kind = AcpCodec.inferToolKind(request.toolName(), request.annotations());
            PermissionScope scope = resolveScope(request, kind);
            Map<String, Boolean> sessionCache = rememberedDecisions.get(sessionId);
            if (sessionCache != null) {
                Boolean remembered = sessionCache.get(scope.cacheKey());
                if (Boolean.TRUE.equals(remembered)) return Approval.Decision.approved();
                if (Boolean.FALSE.equals(remembered)) {
                    return Approval.Decision.denied("Rejected by user policy for tool \"" + request.toolName() + "\"");
                }
            }

            String title = AcpCodec.formatToolTitle(request.toolName(), request.arguments());
            List<PermissionOption> options = List.of(
                    new PermissionOption("allow_once", "Allow once", PermissionKind.ALLOW_ONCE),
                    new PermissionOption("allow_always", scope.allowAlwaysLabel(), PermissionKind.ALLOW_ALWAYS),
                    new PermissionOption("reject_once", "Reject once", PermissionKind.REJECT_ONCE),
                    new PermissionOption("reject_always", scope.rejectAlwaysLabel(), PermissionKind.REJECT_ALWAYS));
            PermissionOutcome outcome = requestPermission(
                    sessionId,
                    request.toolCallId(),
                    title,
                    request.toolName(),
                    kind,
                    request.arguments(),
                    options,
                    cancel);

            return switch (outcome) {
                case PermissionOutcome.Cancelled ignored ->
                    Approval.Decision.denied("Permission request cancelled by user");
                case PermissionOutcome.Selected(String optionId) -> {
                    if ("allow_always".equals(optionId)) {
                        remember(sessionId, scope.cacheKey(), true);
                        yield Approval.Decision.approved();
                    }
                    if ("allow_once".equals(optionId)) {
                        yield Approval.Decision.approved();
                    }
                    if ("reject_always".equals(optionId)) {
                        remember(sessionId, scope.cacheKey(), false);
                        yield Approval.Decision.denied(
                                "Rejected by user policy for tool \"" + request.toolName() + "\"");
                    }
                    yield Approval.Decision.denied(
                            "Permission rejected by user for tool \"" + request.toolName() + "\"");
                }
            };
        };
    }

    private record PermissionScope(String cacheKey, String allowAlwaysLabel, String rejectAlwaysLabel) {}

    private static PermissionScope resolveScope(Approval.Request request, String kind) {
        String toolName = request.toolName();
        Map<String, Object> args = request.arguments();
        if ("execute".equals(kind) || args.get("command") instanceof String) {
            String cmd = args.get("command") instanceof String s ? s.trim() : JsonCodec.write(args);
            String cwd = args.get("cwd") instanceof String c && !c.isBlank() ? c.trim() : "";
            String key = cwd.isEmpty() ? toolName + "|cmd:" + cmd : toolName + "|cwd:" + cwd + "|cmd:" + cmd;
            return new PermissionScope(key, "Always allow this command", "Always reject this command");
        }
        for (String targetKey : List.of("path", "file", "url")) {
            if (args.get(targetKey) instanceof String s && !s.isBlank()) {
                return new PermissionScope(
                        toolName + "|" + targetKey + ":" + s.trim(),
                        "Always allow for this " + targetKey,
                        "Always reject for this " + targetKey);
            }
        }
        if (!args.isEmpty()
                && (request.annotations().destructive() || request.annotations().openWorld())) {
            return new PermissionScope(
                    toolName + "|args:" + JsonCodec.writeCanonical(args),
                    "Always allow with these arguments",
                    "Always reject with these arguments");
        }
        return new PermissionScope(toolName, "Always allow", "Always reject");
    }

    /** Sends an explicit {@code session/request_permission} request to the ACP client. */
    public PermissionOutcome requestPermission(
            String sessionId,
            String toolCallId,
            String title,
            String toolName,
            String kind,
            Map<String, Object> rawInput,
            List<PermissionOption> options,
            CancellationToken cancellation) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(toolCallId, "toolCallId");
        List<PermissionOption> effective = (options == null || options.isEmpty()) ? DEFAULT_OPTIONS : options;

        Map<String, Object> toolCall = JsonCodec.obj(
                "toolCallId", toolCallId,
                "title", title,
                "name", toolName,
                "kind", kind,
                "status", "pending",
                "rawInput", (rawInput != null && !rawInput.isEmpty()) ? rawInput : null);

        List<Map<String, Object>> encodedOptions = effective.stream()
                .map(opt -> JsonCodec.obj(
                        "optionId",
                        opt.optionId(),
                        "name",
                        opt.name(),
                        "kind",
                        opt.kind().wire()))
                .toList();

        Object result = callRpc(
                "session/request_permission",
                JsonCodec.obj("sessionId", sessionId, "toolCall", toolCall, "options", encodedOptions),
                cancellation);
        if (result instanceof Map<?, ?> map && map.get("outcome") instanceof Map<?, ?> outcome) {
            if ("selected".equals(AcpCodec.str(outcome.get("outcome")))) {
                String selectedId = AcpCodec.str(outcome.get("optionId"));
                if (selectedId != null) return new PermissionOutcome.Selected(selectedId);
            }
        }
        return new PermissionOutcome.Cancelled();
    }

    /**
     * Reads a text file (including unsaved editor buffers) via ACP v1 {@code fs/read_text_file}.
     *
     * @throws JiException if the client did not advertise {@code fs.readTextFile}
     */
    public String readTextFile(String sessionId, String path, Integer line, Integer limit) {
        return readTextFile(sessionId, path, line, limit, CancellationToken.none());
    }

    public String readTextFile(
            String sessionId, String path, Integer line, Integer limit, CancellationToken cancellation) {
        if (!capabilities.readTextFile()) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "ACP client does not support fs/read_text_file");
        }
        Object result = callRpc(
                "fs/read_text_file",
                JsonCodec.obj(
                        "sessionId",
                        Objects.requireNonNull(sessionId, "sessionId"),
                        "path",
                        Objects.requireNonNull(path, "path"),
                        "line",
                        line,
                        "limit",
                        limit),
                cancellation);
        if (result instanceof Map<?, ?> map && map.get("content") instanceof String content) {
            return content;
        }
        return "";
    }

    /**
     * Writes text content via ACP v1 {@code fs/write_text_file}.
     *
     * @throws JiException if the client did not advertise {@code fs.writeTextFile}
     */
    public void writeTextFile(String sessionId, String path, String content) {
        writeTextFile(sessionId, path, content, CancellationToken.none());
    }

    public void writeTextFile(String sessionId, String path, String content, CancellationToken cancellation) {
        if (!capabilities.writeTextFile()) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "ACP client does not support fs/write_text_file");
        }
        callRpc(
                "fs/write_text_file",
                JsonCodec.obj(
                        "sessionId", Objects.requireNonNull(sessionId, "sessionId"),
                        "path", Objects.requireNonNull(path, "path"),
                        "content", Objects.requireNonNull(content, "content")),
                cancellation);
    }

    /** Publishes a complete execution checklist via ACP v1 {@code session/update} ({@code plan}). */
    public void updatePlan(String sessionId, List<PlanEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        rpc.sendNotification(
                "session/update",
                JsonCodec.obj(
                        "sessionId", sessionId, "update", AcpCodec.planUpdate(entries == null ? List.of() : entries)));
    }

    private Object callRpc(String method, Map<String, Object> params, CancellationToken cancellation) {
        try {
            return rpc.sendRequest(method, params, cancellation);
        } catch (AcpRpc.RpcException e) {
            throw new JiException(JiException.Code.TOOL, e.getMessage(), e);
        }
    }

    private void remember(String sessionId, String scopeKey, boolean allow) {
        if (sessionId == null || scopeKey == null) return;
        rememberedDecisions
                .computeIfAbsent(sessionId, ignored -> new ConcurrentHashMap<>())
                .put(scopeKey, allow);
    }
}
