package io.github.bubbletea007.ji.acp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;

/**
 * Bidirectional JSON-RPC 2.0 transport over newline-delimited JSON (NDJSON).
 *
 * <p>Incoming responses and notifications resolve on the reader loop while incoming requests run on
 * virtual threads so bidirectional callbacks (e.g. {@code session/request_permission}) and
 * {@code session/cancel} notifications never deadlock. Outbound frames serialize behind a single
 * write lock, and transport errors close outside the lock without self-joining worker threads.
 */
final class AcpRpc implements AutoCloseable {
    static final int MAX_LINE_CHARS = 16 * 1024 * 1024;
    static final int ERR_PARSE = -32700;
    static final int ERR_INVALID_REQUEST = -32600;
    static final int ERR_METHOD_NOT_FOUND = -32601;
    static final int ERR_INVALID_PARAMS = -32602;
    static final int ERR_INTERNAL = -32603;
    static final int ERR_REQUEST_CANCELLED = -32800;
    static final int ERR_RESOURCE_NOT_FOUND = -32002;

    @FunctionalInterface
    interface RequestHandler {
        Object handle(String method, Map<String, Object> params) throws RpcException;
    }

    @FunctionalInterface
    interface PrepareHandler {
        void prepare(Object id, String method, Map<String, Object> params) throws RpcException;
    }

    @FunctionalInterface
    interface NotificationHandler {
        void handle(String method, Map<String, Object> params);
    }

    static final class RpcException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int code;

        RpcException(int code, String message) {
            super(message == null ? "RPC error " + code : message);
            this.code = code;
        }

        int code() {
            return code;
        }
    }

    private final BufferedReader reader;
    private final OutputStream out;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicLong nextId = new AtomicLong(1);
    private final ConcurrentHashMap<String, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore concurrencyLimit = new java.util.concurrent.Semaphore(64);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();

    AcpRpc(InputStream in, OutputStream out) {
        this.reader =
                new BufferedReader(new InputStreamReader(Objects.requireNonNull(in, "in"), StandardCharsets.UTF_8));
        this.out = Objects.requireNonNull(out, "out");
    }

    void serveLoop(RequestHandler onRequest, NotificationHandler onNotification) throws IOException {
        serveLoop(onRequest, onNotification, null);
    }

    /** Runs the blocking NDJSON read loop until EOF or transport failure. */
    void serveLoop(RequestHandler onRequest, NotificationHandler onNotification, PrepareHandler onPrepare)
            throws IOException {
        Objects.requireNonNull(onRequest, "onRequest");
        Objects.requireNonNull(onNotification, "onNotification");
        try {
            String line;
            while (!closed.get() && (line = readBoundedLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) dispatchLine(trimmed, onRequest, onNotification, onPrepare);
            }
        } finally {
            close();
        }
    }

    private String readBoundedLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        boolean eof = true;
        while ((ch = reader.read()) != -1) {
            eof = false;
            if (ch == '\n') break;
            if (ch == '\r') {
                reader.mark(1);
                int next = reader.read();
                if (next != '\n' && next != -1) reader.reset();
                break;
            }
            if (sb.length() >= MAX_LINE_CHARS) {
                throw new IOException("ACP NDJSON frame exceeds max line length (" + MAX_LINE_CHARS + " chars)");
            }
            sb.append((char) ch);
        }
        return eof ? null : sb.toString();
    }

    void sendNotification(String method, Map<String, Object> params) {
        if (!closed.get()) writeFrame(JsonCodec.obj("jsonrpc", "2.0", "method", method, "params", params));
    }

    @SuppressWarnings("try")
    Object sendRequest(String method, Map<String, Object> params, CancellationToken cancellation) {
        CancellationToken cancel = cancellation == null ? CancellationToken.none() : cancellation;
        cancel.throwIfCancelled();
        if (closed.get()) throw new RpcException(ERR_INTERNAL, "ACP transport is closed");
        long id = nextId.getAndIncrement();
        String key = idKey(id);
        CompletableFuture<Object> future = new CompletableFuture<>();
        pending.put(key, future);
        if (closed.get()) {
            pending.remove(key, future);
            throw new RpcException(ERR_INTERNAL, "ACP transport is closed");
        }
        try (CancellationToken.Subscription ignored = cancel.onCancel(() -> future.cancel(true))) {
            writeFrame(JsonCodec.obj("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            return future.get();
        } catch (java.util.concurrent.CancellationException e) {
            throw new JiException(JiException.Code.ABORTED, "ACP request cancelled: " + method, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JiException(JiException.Code.ABORTED, "ACP request interrupted: " + method, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RpcException re) throw re;
            if (cause instanceof RuntimeException re) throw re;
            throw new RpcException(ERR_INTERNAL, cause != null ? cause.getMessage() : e.getMessage());
        } finally {
            pending.remove(key, future);
        }
    }

    private void dispatchLine(
            String line, RequestHandler onRequest, NotificationHandler onNotification, PrepareHandler onPrepare) {
        Map<String, Object> msg;
        try {
            Map<String, Object> parsed = JsonCodec.readMap(line);
            msg = parsed;
        } catch (RuntimeException e) {
            sendError(null, ERR_PARSE, "Invalid JSON: " + e.getMessage());
            return;
        }
        if (msg == null) {
            sendError(null, ERR_INVALID_REQUEST, "JSON-RPC message must be an object");
            return;
        }

        boolean hasId = msg.containsKey("id");
        Object id = msg.get("id");
        Object methodObj = msg.get("method");

        if (methodObj == null && hasId && (msg.containsKey("result") || msg.containsKey("error"))) {
            handleResponse(id, msg);
            return;
        }
        if (!(methodObj instanceof String method) || method.isBlank()) {
            sendError(hasId ? id : null, ERR_INVALID_REQUEST, "Missing or invalid method");
            return;
        }

        Map<String, Object> params;
        Object rawParams = msg.get("params");
        if (rawParams == null) {
            params = Map.of();
        } else if (rawParams instanceof Map<?, ?> map) {
            params = toStringKeyMap(map);
        } else {
            sendError(hasId ? id : null, ERR_INVALID_PARAMS, "Params must be a JSON object");
            return;
        }

        if (!hasId) {
            try {
                onNotification.handle(method, params);
            } catch (RuntimeException ignored) {
            }
            return;
        }
        if (id == null) {
            sendError(null, ERR_INVALID_REQUEST, "Request id must not be null");
            return;
        }

        if ("initialize".equals(method)) {
            executeRequest(id, method, params, onRequest);
            return;
        }
        if (onPrepare != null) {
            try {
                onPrepare.prepare(id, method, params);
            } catch (RpcException e) {
                sendError(id, e.code(), e.getMessage());
                return;
            }
        }
        workers.execute(() -> {
            try {
                concurrencyLimit.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sendError(id, ERR_REQUEST_CANCELLED, "Request interrupted");
                return;
            }
            try {
                executeRequest(id, method, params, onRequest);
            } finally {
                concurrencyLimit.release();
            }
        });
    }

    private void executeRequest(Object id, String method, Map<String, Object> params, RequestHandler onRequest) {
        try {
            Object result = onRequest.handle(method, params);
            sendResult(id, result == null ? Map.of() : result);
        } catch (RpcException e) {
            sendError(id, e.code(), e.getMessage());
        } catch (IllegalArgumentException e) {
            sendError(id, ERR_INVALID_PARAMS, e.getMessage());
        } catch (JiException e) {
            int code = e.code() == JiException.Code.ABORTED ? ERR_REQUEST_CANCELLED : ERR_INTERNAL;
            sendError(id, code, e.getMessage());
        } catch (Throwable t) {
            sendError(
                    id,
                    ERR_INTERNAL,
                    t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    private void handleResponse(Object id, Map<String, Object> msg) {
        CompletableFuture<Object> future = pending.remove(idKey(id));
        if (future == null) return;
        if (msg.get("error") instanceof Map<?, ?> errMap) {
            int code = errMap.get("code") instanceof Number n ? n.intValue() : ERR_INTERNAL;
            String message = errMap.get("message") != null ? String.valueOf(errMap.get("message")) : "Client RPC error";
            future.completeExceptionally(new RpcException(code, message));
        } else {
            future.complete(msg.get("result"));
        }
    }

    private void sendResult(Object id, Object result) {
        if (!closed.get()) writeFrame(JsonCodec.obj("jsonrpc", "2.0", "id", id, "result", result));
    }

    private void sendError(Object id, int code, String message) {
        if (!closed.get()) {
            // Preserve explicit "id": null as required by JSON-RPC 2.0 for parse/invalid-request errors.
            Map<String, Object> frame = new LinkedHashMap<>(4);
            frame.put("jsonrpc", "2.0");
            frame.put("id", id);
            frame.put("error", JsonCodec.obj("code", code, "message", message == null ? "Error" : message));
            writeFrame(frame);
        }
    }

    private void writeFrame(Map<String, Object> frame) {
        byte[] bytes = (JsonCodec.write(frame) + "\n").getBytes(StandardCharsets.UTF_8);
        boolean ioFailed = false;
        writeLock.lock();
        try {
            if (closed.get()) return;
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            ioFailed = true;
        } finally {
            writeLock.unlock();
        }
        if (ioFailed) close();
    }

    private static String idKey(Object id) {
        if (id == null) return "null";
        return id instanceof Number n ? "n:" + n.longValue() : "s:" + id;
    }

    static Map<String, Object> toStringKeyMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        pending.forEach((k, f) -> f.completeExceptionally(new RpcException(ERR_INTERNAL, "ACP connection closed")));
        pending.clear();
        workers.shutdownNow();
        try {
            reader.close();
        } catch (IOException ignored) {
        }
        writeLock.lock();
        try {
            out.close();
        } catch (IOException ignored) {
        } finally {
            writeLock.unlock();
        }
    }
}
