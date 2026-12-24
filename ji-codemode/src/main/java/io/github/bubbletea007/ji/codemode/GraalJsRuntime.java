package io.github.bubbletea007.ji.codemode;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;

/**
 * Package-private GraalJS Community sandbox runtime implementing single-owner-thread JS execution
 * paired with concurrent Java 21 Virtual Thread tool dispatch and hard cancellation via
 * {@link ResourceLimits} and {@link Context#close(boolean)}.
 */
final class GraalJsRuntime implements AutoCloseable {
    private static final Source PRELUDE_SOURCE = Source.newBuilder(
                    "js", CodeModePrelude.SOURCE, "ji-codemode-prelude.js")
            .cached(true)
            .buildLiteral();

    private sealed interface HostEvent permits HostEvent.ToolSettled, HostEvent.Cancelled {
        record ToolSettled(int id, boolean ok, String payloadJson) implements HostEvent {}

        record Cancelled() implements HostEvent {}
    }

    private static final HostEvent.Cancelled CANCEL_EVENT = new HostEvent.Cancelled();
    private static final int MAX_TOOL_META_CACHE = 256;

    private record ToolMetaKey(String name, String description, Map<String, Object> schema) {}

    private final Engine engine;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<ToolMetaKey, Map<String, Object>> toolMetaCache =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<ToolMetaKey, Map<String, Object>> eldest) {
                    return size() > MAX_TOOL_META_CACHE;
                }
            });

    GraalJsRuntime() {
        this.engine = Engine.newBuilder("js")
                .option("engine.WarnInterpreterOnly", "false")
                .build();
    }

    CodeSandbox.Execution execute(
            String code,
            List<CodeSandbox.ToolSpec> tools,
            Map<String, Object> storeSnapshot,
            CodeSandbox.Limits limits,
            CancellationToken parentCancel) {
        long startedNanos = System.nanoTime();
        if (closed.get()) {
            return failed(
                    List.of(),
                    List.of(),
                    new CodeSandbox.ErrorInfo(CodeSandbox.ErrorInfo.Kind.SANDBOX, "Closed", "Sandbox is closed", ""),
                    startedNanos);
        }
        if (parentCancel.isCancelled()) {
            return failed(
                    List.of(),
                    List.of(),
                    new CodeSandbox.ErrorInfo(
                            CodeSandbox.ErrorInfo.Kind.ABORTED, "Aborted", "Execution cancelled before start", ""),
                    startedNanos);
        }

        Map<String, CodeSandbox.ToolSpec> toolsByName = new LinkedHashMap<>();
        List<Map<String, Object>> toolDescriptors = new ArrayList<>(tools.size());
        for (CodeSandbox.ToolSpec spec : tools) {
            toolsByName.put(spec.name(), spec);
            ToolMetaKey metaKey = new ToolMetaKey(
                    spec.name(), spec.description(), spec.parameters().toMap());
            Map<String, Object> desc = toolMetaCache.computeIfAbsent(
                    metaKey,
                    k -> JsonCodec.obj(
                            "name", k.name(),
                            "jsName", SchemaToTypeScript.toJsIdentifier(k.name()),
                            "description", k.description(),
                            "signature",
                                    SchemaToTypeScript.renderSignature(
                                            spec, SchemaToTypeScript.DEFAULT_MAX_SCHEMA_CHARS)));
            toolDescriptors.add(desc);
        }

        String toolsJson = JsonCodec.write(toolDescriptors);
        String storeJson = JsonCodec.write(storeSnapshot);
        String limitsJson = JsonCodec.write(JsonCodec.obj(
                "maxOutputChars", limits.maxOutputChars(),
                "maxOutputItems", limits.maxOutputItems(),
                "maxStoreValueChars", limits.maxStoreValueChars(),
                "maxStoreTotalChars", limits.maxStoreTotalChars()));

        List<Content> outputs = Collections.synchronizedList(new ArrayList<>());
        List<CodeSandbox.ToolInvocation> invocations = Collections.synchronizedList(new ArrayList<>());
        BlockingQueue<HostEvent> queue = new LinkedBlockingQueue<>();
        Semaphore concurrencyGate = new Semaphore(limits.maxConcurrentToolCalls());
        AtomicInteger totalToolCalls = new AtomicInteger();
        AtomicInteger inFlightTools = new AtomicInteger();
        Set<Thread> toolThreads = ConcurrentHashMap.newKeySet();
        AtomicReference<JiException> terminalToolError = new AtomicReference<>();
        AtomicBoolean doneFlag = new AtomicBoolean(false);
        AtomicReference<DonePayload> donePayload = new AtomicReference<>();

        ResourceLimits resourceLimits = ResourceLimits.newBuilder()
                .statementLimit(limits.maxStatements(), null)
                .build();

        try (CancellationToken runCancel = CancellationToken.withTimeout(limits.timeout(), parentCancel)) {
            Context context = Context.newBuilder("js")
                    .engine(engine)
                    .allowAllAccess(false)
                    .allowHostAccess(HostAccess.NONE)
                    .allowIO(IOAccess.NONE)
                    .allowNativeAccess(false)
                    .allowCreateThread(false)
                    .allowCreateProcess(false)
                    .allowEnvironmentAccess(EnvironmentAccess.NONE)
                    .allowHostClassLookup(name -> false)
                    .option("js.ecmascript-version", "2024")
                    .option("js.console", "false")
                    .out(OutputStream.nullOutputStream())
                    .err(OutputStream.nullOutputStream())
                    .resourceLimits(resourceLimits)
                    .build();
            CancellationToken.Subscription cancelSub = runCancel.onCancel(() -> {
                queue.offer(CANCEL_EVENT);
                try {
                    context.close(true);
                } catch (Throwable ignored) {
                }
            });

            ProxyExecutable bridge = arguments -> {
                String kind = arguments.length > 0 ? arguments[0].asString() : "";
                switch (kind) {
                    case "output_text" -> {
                        String text = arguments.length > 1 ? arguments[1].asString() : "";
                        outputs.add(Content.text(text));
                    }
                    case "output_image" -> {
                        String data = arguments.length > 1 ? arguments[1].asString() : "";
                        String mime = arguments.length > 2 ? arguments[2].asString() : "";
                        outputs.add(Content.image(data, mime));
                    }
                    case "done" -> {
                        boolean ok = arguments.length > 1 && arguments[1].asBoolean();
                        String payload =
                                arguments.length > 2 && !arguments[2].isNull() ? arguments[2].asString() : "null";
                        String writes = arguments.length > 3 && !arguments[3].isNull() ? arguments[3].asString() : null;
                        if (doneFlag.compareAndSet(false, true)) {
                            donePayload.set(new DonePayload(ok, payload, writes));
                        }
                    }
                    case "call" -> {
                        int callId = arguments[1].asInt();
                        String toolName = arguments[2].asString();
                        String argsJson = arguments[3].asString();
                        dispatchToolCall(
                                callId,
                                toolName,
                                argsJson,
                                toolsByName,
                                limits,
                                totalToolCalls,
                                inFlightTools,
                                toolThreads,
                                terminalToolError,
                                concurrencyGate,
                                invocations,
                                queue,
                                runCancel);
                    }
                    default -> {}
                }
                return null;
            };

            try {
                Value preludeFactory = context.eval(PRELUDE_SOURCE);
                Value controller = preludeFactory.execute(bridge, toolsJson, storeJson, limitsJson);
                Value runFn = controller.getMember("run");
                Value settleFn = controller.getMember("settle");
                Value pendingCountFn = controller.getMember("pendingCount");

                runFn.executeVoid(code);

                while (!doneFlag.get()) {
                    JiException term = terminalToolError.get();
                    if (term != null) throw term;
                    if (runCancel.isCancelled()) {
                        return cancelledResult(parentCancel, outputs, invocations, startedNanos);
                    }
                    if (inFlightTools.get() == 0 && queue.isEmpty()) {
                        int jsPending = pendingCountFn.execute().asInt();
                        if (jsPending == 0 && !doneFlag.get()) {
                            return failed(
                                    outputs,
                                    invocations,
                                    new CodeSandbox.ErrorInfo(
                                            CodeSandbox.ErrorInfo.Kind.STALLED,
                                            "StalledError",
                                            "Script stalled on an unresolved promise with no pending tool calls.",
                                            ""),
                                    startedNanos);
                        }
                    }
                    HostEvent event;
                    try {
                        event = queue.take();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return cancelledResult(parentCancel, outputs, invocations, startedNanos);
                    }
                    if (event instanceof HostEvent.Cancelled) {
                        JiException cancelledTerm = terminalToolError.get();
                        if (cancelledTerm != null) throw cancelledTerm;
                        return cancelledResult(parentCancel, outputs, invocations, startedNanos);
                    }
                    if (event instanceof HostEvent.ToolSettled settled) {
                        JiException settledTerm = terminalToolError.get();
                        if (settledTerm != null) throw settledTerm;
                        if (runCancel.isCancelled()) {
                            return cancelledResult(parentCancel, outputs, invocations, startedNanos);
                        }
                        settleFn.executeVoid(settled.id(), settled.ok(), settled.payloadJson());
                    }
                }
            } catch (PolyglotException e) {
                JiException term = terminalToolError.get();
                if (term != null) throw term;
                if (e.isCancelled() || e.isResourceExhausted()) {
                    if (parentCancel.isCancelled()) {
                        return cancelledResult(parentCancel, outputs, invocations, startedNanos);
                    }
                    if (runCancel.isCancelled()) {
                        return failed(
                                outputs,
                                invocations,
                                new CodeSandbox.ErrorInfo(
                                        CodeSandbox.ErrorInfo.Kind.TIMEOUT,
                                        "TimeoutError",
                                        "Script exceeded timeout (" + limits.timeout() + ")",
                                        ""),
                                startedNanos);
                    }
                    return failed(
                            outputs,
                            invocations,
                            new CodeSandbox.ErrorInfo(
                                    CodeSandbox.ErrorInfo.Kind.LIMIT_EXCEEDED,
                                    "ResourceLimitError",
                                    "Script exceeded statement limit (" + limits.maxStatements() + ")",
                                    ""),
                            startedNanos);
                }
                if (e.isSyntaxError()) {
                    return failed(
                            outputs,
                            invocations,
                            new CodeSandbox.ErrorInfo(
                                    CodeSandbox.ErrorInfo.Kind.SYNTAX, "SyntaxError", e.getMessage(), ""),
                            startedNanos);
                }
                return failed(
                        outputs,
                        invocations,
                        new CodeSandbox.ErrorInfo(
                                CodeSandbox.ErrorInfo.Kind.RUNTIME, "RuntimeError", e.getMessage(), ""),
                        startedNanos);
            } finally {
                // Detach context close hook before cancelling and joining remaining in-flight tool virtual threads.
                cancelSub.close();
                runCancel.cancel();
                try {
                    context.close(true);
                } catch (Throwable ignored) {
                }
                long joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                for (Thread worker : List.copyOf(toolThreads)) {
                    long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(joinDeadline - System.nanoTime()));
                    if (System.nanoTime() >= joinDeadline) break;
                    try {
                        worker.join(remMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            JiException term = terminalToolError.get();
            if (term != null) throw term;

            DonePayload finished = donePayload.get();
            if (finished == null) {
                return failed(
                        outputs,
                        invocations,
                        new CodeSandbox.ErrorInfo(
                                CodeSandbox.ErrorInfo.Kind.SANDBOX,
                                "SandboxError",
                                "Script terminated without result",
                                ""),
                        startedNanos);
            }
            if (finished.ok()) {
                Object returnVal = parseReturnValue(finished.payloadJson());
                CodeSandbox.StoreDelta delta = parseStoreDelta(finished.writesJson());
                return new CodeSandbox.Execution(
                        new CodeSandbox.Result(
                                true,
                                returnVal,
                                List.copyOf(outputs),
                                List.copyOf(invocations),
                                null,
                                elapsedMs(startedNanos)),
                        delta);
            }
            return failed(outputs, invocations, parseJsError(finished.payloadJson()), startedNanos);
        }
    }

    private void dispatchToolCall(
            int callId,
            String toolName,
            String argsJson,
            Map<String, CodeSandbox.ToolSpec> toolsByName,
            CodeSandbox.Limits limits,
            AtomicInteger totalToolCalls,
            AtomicInteger inFlightTools,
            Set<Thread> toolThreads,
            AtomicReference<JiException> terminalToolError,
            Semaphore concurrencyGate,
            List<CodeSandbox.ToolInvocation> invocations,
            BlockingQueue<HostEvent> queue,
            CancellationToken runCancel) {
        CodeSandbox.ToolSpec spec = toolsByName.get(toolName);
        if (spec == null) {
            queue.offer(new HostEvent.ToolSettled(
                    callId, false, JsonCodec.write(JsonCodec.obj("message", "Unknown tool: " + toolName))));
            return;
        }
        int callNumber = totalToolCalls.incrementAndGet();
        if (callNumber > limits.maxToolCalls()) {
            queue.offer(new HostEvent.ToolSettled(
                    callId,
                    false,
                    JsonCodec.write(JsonCodec.obj(
                            "message",
                            "Tool call limit exceeded (max " + limits.maxToolCalls() + " calls per script)"))));
            return;
        }

        Map<String, Object> parsedArgs;
        try {
            parsedArgs = JsonCodec.readMap(argsJson);
        } catch (RuntimeException e) {
            queue.offer(new HostEvent.ToolSettled(
                    callId,
                    false,
                    JsonCodec.write(JsonCodec.obj("message", "Invalid tool arguments JSON: " + e.getMessage()))));
            return;
        }

        inFlightTools.incrementAndGet();
        Thread worker = Thread.ofVirtual().name("ji-codemode-tool-" + callId).unstarted(() -> {
            Thread self = Thread.currentThread();
            long toolStart = System.nanoTime();
            boolean acquired = false;
            try {
                runCancel.runInterruptibly(() -> {
                    concurrencyGate.acquire();
                    return null;
                });
                acquired = true;
                runCancel.throwIfCancelled();
                Object value = spec.handler().execute(parsedArgs, runCancel);
                invocations.add(new CodeSandbox.ToolInvocation(toolName, parsedArgs, false, elapsedMs(toolStart)));
                queue.offer(new HostEvent.ToolSettled(callId, true, JsonCodec.write(value)));
            } catch (Throwable t) {
                if (t instanceof JiException je && isTerminalToolError(je)) {
                    terminalToolError.compareAndSet(null, je);
                    runCancel.cancel();
                    return;
                }
                if (!runCancel.isCancelled()) {
                    invocations.add(new CodeSandbox.ToolInvocation(toolName, parsedArgs, true, elapsedMs(toolStart)));
                    String msg = t.getMessage() != null && !t.getMessage().isBlank()
                            ? t.getMessage()
                            : t.getClass().getSimpleName();
                    queue.offer(
                            new HostEvent.ToolSettled(callId, false, JsonCodec.write(JsonCodec.obj("message", msg))));
                }
            } finally {
                if (acquired) concurrencyGate.release();
                toolThreads.remove(self);
                inFlightTools.decrementAndGet();
            }
        });
        toolThreads.add(worker);
        worker.start();
    }

    private static boolean isTerminalToolError(JiException e) {
        return switch (e.code()) {
            case INVALID_CONFIG, GUARDRAIL, BUDGET_EXCEEDED -> true;
            default -> false;
        };
    }

    private static CodeSandbox.Execution cancelledResult(
            CancellationToken parentCancel,
            List<Content> outputs,
            List<CodeSandbox.ToolInvocation> invocations,
            long startedNanos) {
        if (parentCancel.isCancelled()) {
            return failed(
                    outputs,
                    invocations,
                    new CodeSandbox.ErrorInfo(
                            CodeSandbox.ErrorInfo.Kind.ABORTED, "Aborted", "Script execution cancelled", ""),
                    startedNanos);
        }
        return failed(
                outputs,
                invocations,
                new CodeSandbox.ErrorInfo(
                        CodeSandbox.ErrorInfo.Kind.TIMEOUT, "TimeoutError", "Script execution timed out", ""),
                startedNanos);
    }

    private static CodeSandbox.Execution failed(
            List<Content> outputs,
            List<CodeSandbox.ToolInvocation> invocations,
            CodeSandbox.ErrorInfo error,
            long startedNanos) {
        return new CodeSandbox.Execution(
                new CodeSandbox.Result(
                        false, null, List.copyOf(outputs), List.copyOf(invocations), error, elapsedMs(startedNanos)),
                CodeSandbox.StoreDelta.EMPTY);
    }

    private static Object parseReturnValue(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) return null;
        try {
            return JsonCodec.read(json, Object.class);
        } catch (RuntimeException e) {
            return json;
        }
    }

    @SuppressWarnings("unchecked")
    private static CodeSandbox.StoreDelta parseStoreDelta(String writesJson) {
        if (writesJson == null || writesJson.isBlank()) return CodeSandbox.StoreDelta.EMPTY;
        try {
            Map<String, Object> raw = JsonCodec.readMap(writesJson);
            Map<String, Object> set = raw.get("set") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            Set<String> deleted = new LinkedHashSet<>();
            if (raw.get("deleted") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String s && !s.isBlank()) deleted.add(s);
                }
            }
            return new CodeSandbox.StoreDelta(set, deleted);
        } catch (RuntimeException e) {
            return CodeSandbox.StoreDelta.EMPTY;
        }
    }

    private static CodeSandbox.ErrorInfo parseJsError(String payloadJson) {
        try {
            Map<String, Object> map = JsonCodec.readMap(payloadJson);
            String kindStr = map.get("kind") instanceof String s ? s : "RUNTIME";
            CodeSandbox.ErrorInfo.Kind kind =
                    "SYNTAX".equals(kindStr) ? CodeSandbox.ErrorInfo.Kind.SYNTAX : CodeSandbox.ErrorInfo.Kind.RUNTIME;
            String name = map.get("name") instanceof String s ? s : "Error";
            String message = map.get("message") instanceof String s ? s : "";
            String stack = map.get("stack") instanceof String s ? s : "";
            return new CodeSandbox.ErrorInfo(kind, name, message, stack);
        } catch (RuntimeException e) {
            return new CodeSandbox.ErrorInfo(CodeSandbox.ErrorInfo.Kind.RUNTIME, "Error", payloadJson, "");
        }
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private record DonePayload(boolean ok, String payloadJson, String writesJson) {}

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            engine.close();
        }
    }
}
