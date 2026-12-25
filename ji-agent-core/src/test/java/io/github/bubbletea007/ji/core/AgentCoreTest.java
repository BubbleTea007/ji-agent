package io.github.bubbletea007.ji.core;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Prompt;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.TypeToken;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.middleware.Interceptors;
import io.github.bubbletea007.ji.middleware.SignalBus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentCoreTest {

    record Empty() {}

    @Description("Invoice")
    record Invoice(String vendor, double total, Optional<String> note) {}

    interface MathApi {
        @Tool("Add two integers")
        int add(@Description("a") int a, @Description("b") int b, AgentTool.Context ctx);
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface Nullable {}

    static final class OptionalAndConcurrencyTools {
        @Tool(value = "Search items", destructive = true, concurrency = AgentTool.ToolConcurrency.PARALLEL)
        public String search(
                @Description("Filter") @Nullable String filter,
                @Description("Tags") Optional<List<String>> tags,
                @Description("Aliases") List<Optional<String>> aliases) {
            return (filter == null ? "-" : filter) + ":" + tags.orElse(List.of()) + ":" + aliases;
        }
    }

    // Package-private implementation verifies non-public @Tool interface binding
    static final class MathService implements MathApi {
        @Override
        public int add(int a, int b, AgentTool.Context ctx) {
            ctx.emitProgress("computing");
            return a + b;
        }
    }

    @Test
    void atToolBindingStreamingFourStageOnionAndToolGuidelinesWorkEndToEnd() {
        FauxChatModel model = new FauxChatModel()
                .enqueueToolCall("c1", "add", Map.of("a", 1, "b", 2))
                .enqueueText("Sum is 30.");

        AgentTool<Empty> dynamicTool = AgentTool.of("dyn", "Dynamic", Empty.class, (in, ctx) -> ToolResult.text("d"))
                .withGuidelines("Use dyn carefully.");
        List<String> trace = new CopyOnWriteArrayList<>();

        AgentInterceptor onion = AgentInterceptor.aroundRun((call, next) -> {
                    trace.add("runStart");
                    try {
                        return next.proceed(call);
                    } finally {
                        trace.add("runEnd");
                    }
                })
                .andThen(AgentInterceptor.aroundTurn((call, next) -> {
                    trace.add("turnStart:" + call.turn());
                    try {
                        return next.proceed(call);
                    } finally {
                        trace.add("turnEnd:" + call.turn());
                    }
                }))
                .andThen(AgentInterceptor.beforeModel(call -> call.withTool(dynamicTool)))
                .andThen(AgentInterceptor.beforeTool(tc -> {
                    trace.add("rewrite:" + tc.arguments().get("a"));
                    return tc.withArguments(Map.of("a", 10, "b", 20));
                }))
                .andThen(AgentInterceptor.afterTool((tc, res) -> {
                    trace.add("afterTool:" + res.text());
                    return res;
                }));

        Agent agent = Agent.builder(model)
                .systemPrompt("Base")
                .toolsFrom(new MathService())
                .interceptor(onion)
                .onEvent(e -> {
                    throw new IllegalStateException("faulty listener must be isolated");
                })
                .build();

        StringBuilder streamed = new StringBuilder();
        AgentResponse response = agent.stream("Add").onText(streamed::append).complete();

        assertThat(response.text()).isEqualTo("Sum is 30.");
        assertThat(streamed.toString()).isEqualTo("Sum is 30.");
        assertThat(model.requests().getFirst().prompt().systemPrompt()).contains("Use dyn carefully.");
        assertThat(trace)
                .containsExactly(
                        "runStart",
                        "turnStart:1",
                        "rewrite:1",
                        "afterTool:30",
                        "turnEnd:1",
                        "turnStart:2",
                        "turnEnd:2",
                        "runEnd");
    }

    @Test
    void atToolFailsFastWhenCompiledWithoutParametersFlag() throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String className = "io.github.bubbletea007.ji.core.NoParamNamesToolFixture";
        String source = """
                package io.github.bubbletea007.ji.core;
                public final class NoParamNamesToolFixture {
                    @Tool("Echo text")
                    public String echo(String message) { return message; }
                }
                """;
        ByteArrayOutputStream bytecode = new ByteArrayOutputStream();
        try (StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null)) {
            var fileManager = new ForwardingJavaFileManager<>(std) {
                @Override
                public JavaFileObject getJavaFileForOutput(
                        Location loc, String cls, JavaFileObject.Kind kind, FileObject sibling) {
                    return new SimpleJavaFileObject(
                            URI.create("mem:///" + cls.replace('.', '/') + kind.extension), kind) {
                        @Override
                        public OutputStream openOutputStream() {
                            return bytecode;
                        }
                    };
                }
            };
            var unit =
                    new SimpleJavaFileObject(
                            URI.create("mem:///NoParamNamesToolFixture.java"), JavaFileObject.Kind.SOURCE) {
                        @Override
                        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                            return source;
                        }
                    };
            // Deliberately compile WITHOUT -parameters so Parameter#isNamePresent() is false.
            boolean ok = compiler.getTask(null, fileManager, null, List.of("--release", "21"), null, List.of(unit))
                    .call();
            assertThat(ok).isTrue();
        }
        Class<?> loaded = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                byte[] bytes = bytecode.toByteArray();
                return defineClass(className, bytes, 0, bytes.length);
            }
        }.define();
        Object fixture = loaded.getDeclaredConstructor().newInstance();

        assertThatThrownBy(() -> AgentTools.from(fixture))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("-parameters");
    }

    @Test
    void parallelToolsEmitSeriallyCommitInOrderAndNestedToolsRollUpUsage() {
        AgentTool<Empty> slow = AgentTool.of("slow", "Slow", Empty.class, (in, ctx) -> {
            Thread.sleep(40);
            return ToolResult.text("slow-res");
        });
        AgentTool<Empty> helper = AgentTool.of(
                        "helper",
                        "Helper",
                        Empty.class,
                        (in, ctx) -> ToolResult.text("nested").withUsage(new Usage(3, 2, 0, 0, 0, 5)))
                .withExposure(AgentTool.Exposure.DEFERRED);
        AgentTool<Empty> fast = AgentTool.of("fast", "Fast", Empty.class, (in, ctx) -> {
            ToolResult nested = ctx.callTool("helper", Map.of());
            return ToolResult.text("fast:" + nested.text());
        });

        Message.Assistant calls = new Message.Assistant(
                List.of(
                        io.github.bubbletea007.ji.ai.Content.toolCall("c1", "slow", Map.of()),
                        io.github.bubbletea007.ji.ai.Content.toolCall("c2", "fast", Map.of())),
                "faux",
                "faux-model",
                new Usage(10, 5, 0, 0, 0, 15),
                StopReason.TOOL_USE,
                null);
        Agent agent = Agent.builder(new FauxChatModel().enqueue(calls).enqueueText("done"))
                .tool(slow)
                .tool(helper)
                .tool(fast)
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();

        List<String> endOrder = new ArrayList<>();
        List<String> commitOrder = new ArrayList<>();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();

        AgentResponse res = agent.stream("run")
                .onEvent(e -> {
                    maxConcurrent.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        if (e instanceof AgentEvent.ToolExecutionEnd end && end.parentToolCallId() == null) {
                            endOrder.add(end.toolCall().name());
                        }
                        if (e instanceof AgentEvent.MessageEnd(Message.ToolResult tr)) commitOrder.add(tr.toolName());
                    } finally {
                        active.decrementAndGet();
                    }
                })
                .complete();

        assertThat(maxConcurrent.get()).isEqualTo(1);
        assertThat(endOrder).containsExactly("fast", "slow");
        assertThat(commitOrder).containsExactly("slow", "fast");
        assertThat(res.usage().totalTokens()).isEqualTo(35); // 15 + 5 (nested) + 15
    }

    @Test
    void approvalSignalBusPredicateCompositionAndDeniedAndTerminateInMixedBatch() {
        AtomicBoolean wiped = new AtomicBoolean();
        AgentTool<Empty> read = AgentTool.of("read", "Read", Empty.class, (in, ctx) -> ToolResult.text("ok"))
                .readOnly();
        AgentTool<Empty> wipe = AgentTool.of("wipe", "Wipe", Empty.class, (in, ctx) -> {
                    wiped.set(true);
                    return ToolResult.text("wiped");
                })
                .destructive();

        SignalBus bus = new SignalBus();
        AtomicReference<Approval.Request> seen = new AtomicReference<>();
        Approval approval = Approval.builder(bus.approvalHandler(
                        req -> {
                            seen.set(req);
                            Thread.ofVirtual()
                                    .start(() -> bus.decideApproval(
                                            req.requestId(), Approval.Decision.deniedAndTerminate("Blocked")));
                        },
                        Duration.ofSeconds(5)))
                .skipReadOnly()
                .forDestructive()
                .build();

        Message.Assistant mixed = new Message.Assistant(
                List.of(
                        io.github.bubbletea007.ji.ai.Content.toolCall("c1", "read", Map.of()),
                        io.github.bubbletea007.ji.ai.Content.toolCall("c2", "wipe", Map.of())),
                "faux",
                "faux-model",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        Agent agent = Agent.builder(new FauxChatModel().enqueue(mixed).enqueueText("should not run"))
                .tool(read)
                .tool(wipe)
                .interceptor(approval)
                .build();

        try (AgentSession session = agent.newSession("approve-1")) {
            session.followUp("queued follow-up must not override deniedAndTerminate");
            AgentResponse res = session.run("go");
            assertThat(wiped.get()).isFalse();
            assertThat(seen.get().annotations().destructive()).isTrue();
            assertThat(res.turns()).isEqualTo(1);
        }
        bus.close();
    }

    @Test
    void untrustedAnnotationsCannotBypassApprovalForReadOnlyOrDestructivePolicies() {
        AtomicInteger skipReadOnlyApprovals = new AtomicInteger();
        AtomicInteger destructiveApprovals = new AtomicInteger();
        AgentTool<Empty> remoteRead = AgentTool.of(
                        "remote_read", "Remote read", Empty.class, (in, ctx) -> ToolResult.text("ok"))
                .withMetadata(
                        new AgentTool.Metadata(AgentTool.Annotations.UNTRUSTED, AgentTool.Exposure.DIRECT, List.of()));
        Approval skipReadOnly = Approval.builder((request, cancellation) -> {
                    skipReadOnlyApprovals.incrementAndGet();
                    return Approval.Decision.approved();
                })
                .skipReadOnly()
                .build();
        Approval forDestructive = Approval.builder((request, cancellation) -> {
                    destructiveApprovals.incrementAndGet();
                    return Approval.Decision.approved();
                })
                .forDestructive()
                .build();
        Agent agent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("c1", "remote_read", Map.of())
                        .enqueueText("done"))
                .tool(remoteRead)
                .interceptor(skipReadOnly)
                .interceptor(forDestructive)
                .build();

        assertThat(agent.run("go").text()).isEqualTo("done");
        assertThat(skipReadOnlyApprovals).hasValue(1);
        assertThat(destructiveApprovals).hasValue(1);
    }

    @Test
    void messageUpdateCarriesOnlyDeltaAndStreamingSnapshotRemainsAvailable() {
        List<AgentEvent.MessageUpdate> updates = new CopyOnWriteArrayList<>();
        List<String> streamingSnapshots = new CopyOnWriteArrayList<>();
        ChatModel model = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("test", "delta");
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, java.util.function.Consumer<AssistantEvent> ev) {
                ev.accept(new AssistantEvent.TextDelta("he"));
                ev.accept(new AssistantEvent.TextDelta("llo"));
                return new Message.Assistant(
                        List.of(Content.text("hello")), "test", "delta", Usage.ZERO, StopReason.STOP, null);
            }
        };
        Agent agent = Agent.builder(model).build();
        try (AgentSession session = agent.newSession("delta-1")) {
            AgentResponse response = session.stream("go")
                    .onEvent(e -> {
                        if (e instanceof AgentEvent.MessageUpdate update) {
                            updates.add(update);
                            Message.Assistant snap = session.runtimeState().streamingMessage();
                            if (snap != null) streamingSnapshots.add(snap.text());
                        }
                    })
                    .complete();
            assertThat(response.text()).isEqualTo("hello");
            assertThat(session.runtimeState().streamingMessage()).isNull();
        }
        assertThat(updates).hasSize(2);
        assertThat(updates).allSatisfy(update -> assertThat(update.delta()).isNotNull());
        assertThat(streamingSnapshots).containsExactly("he", "hello");
    }

    @Test
    @SuppressWarnings("unchecked")
    void schemaPropertySupportsOptionalAndNullableParameters() {
        var schema = Schema.object()
                .property("note", Optional.class, "Optional note", true)
                .property("tags", new TypeToken<Optional<List<String>>>() {}.type(), "Optional list", false)
                .build();
        Map<String, Object> properties = (Map<String, Object>) schema.toMap().get("properties");
        assertThat(properties).containsKeys("note", "tags");
        assertThat((List<String>) schema.toMap().get("required")).contains("note", "tags");
        Map<String, Object> tagsSchema = (Map<String, Object>) properties.get("tags");
        List<Map<String, Object>> anyOf = (List<Map<String, Object>>) tagsSchema.get("anyOf");
        assertThat(anyOf).hasSize(2);
        assertThat(anyOf.getFirst()).containsEntry("type", "array");
        assertThat((Map<String, Object>) anyOf.getFirst().get("items")).containsEntry("type", "string");
        assertThat(anyOf.getLast()).containsEntry("type", "null");

        // Verify @Tool discovery preserves @Nullable, Optional<List<T>>, and ToolConcurrency.
        List<AgentTool<?>> discovered = AgentTools.discover(new OptionalAndConcurrencyTools());
        assertThat(discovered).hasSize(1);
        AgentTool<?> search = discovered.getFirst();
        assertThat(search.concurrency()).isEqualTo(AgentTool.ToolConcurrency.PARALLEL);
        assertThat(search.metadata().annotations().destructive()).isTrue();
        Map<String, Object> discoveredProps =
                (Map<String, Object>) search.parameters().toMap().get("properties");
        assertThat((Map<String, Object>) discoveredProps.get("filter")).containsKey("anyOf");
        assertThat((Map<String, Object>) discoveredProps.get("tags")).containsKey("anyOf");
        Map<String, Object> aliasesSchema = (Map<String, Object>) discoveredProps.get("aliases");
        assertThat(aliasesSchema).containsEntry("type", "array");
        List<Map<String, Object>> aliasItemVariants =
                (List<Map<String, Object>>) ((Map<String, Object>) aliasesSchema.get("items")).get("anyOf");
        assertThat(aliasItemVariants).containsExactly(Map.of("type", "string"), Map.of("type", "null"));

        Agent agent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall(
                                "c1", "search", Map.of("tags", List.of("a", "b"), "aliases", Arrays.asList("x", null)))
                        .enqueueText("done"))
                .tools(discovered)
                .build();
        AgentResponse res = agent.run("go");
        assertThat(res.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr
                        && tr.text().equals("-:[a, b]:[Optional[x], Optional.empty]"));
    }

    @Test
    void toolConcurrencyExplicitParallelOverridesDestructiveAutoSequential() {
        // 1. Destructive tools with explicit ToolConcurrency.PARALLEL run concurrently in ToolBatch.
        CountDownLatch bothEntered = new CountDownLatch(2);
        AgentTool<Empty> parallelDropA = AgentTool.of("drop_a", "Drop A", Empty.class, (in, ctx) -> {
                    bothEntered.countDown();
                    try {
                        assertThat(bothEntered.await(3, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    return ToolResult.text("ok-a");
                })
                .destructive()
                .withConcurrency(AgentTool.ToolConcurrency.PARALLEL);
        AgentTool<Empty> parallelDropB = AgentTool.of("drop_b", "Drop B", Empty.class, (in, ctx) -> {
                    bothEntered.countDown();
                    try {
                        assertThat(bothEntered.await(3, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    return ToolResult.text("ok-b");
                })
                .destructive()
                .withConcurrency(AgentTool.ToolConcurrency.PARALLEL);

        Message.Assistant parallelCalls = new Message.Assistant(
                List.of(Content.toolCall("p1", "drop_a", Map.of()), Content.toolCall("p2", "drop_b", Map.of())),
                "faux",
                "faux-model",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        Agent parallelAgent = Agent.builder(
                        new FauxChatModel().enqueue(parallelCalls).enqueueText("done"))
                .tools(parallelDropA, parallelDropB)
                .build();
        assertThat(parallelAgent.run("go").text()).isEqualTo("done");

        // 2. Destructive tools with default ToolConcurrency.AUTO serialize in ToolBatch.
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AgentTool<Empty> autoDrop = AgentTool.of("auto_drop", "Auto drop", Empty.class, (in, ctx) -> {
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        active.decrementAndGet();
                    }
                    return ToolResult.text("ok");
                })
                .destructive();
        assertThat(autoDrop.concurrency()).isEqualTo(AgentTool.ToolConcurrency.AUTO);
        Message.Assistant autoCalls = new Message.Assistant(
                List.of(Content.toolCall("s1", "auto_drop", Map.of()), Content.toolCall("s2", "auto_drop", Map.of())),
                "faux",
                "faux-model",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        Agent autoAgent = Agent.builder(new FauxChatModel().enqueue(autoCalls).enqueueText("done"))
                .tool(autoDrop)
                .build();
        assertThat(autoAgent.run("go").text()).isEqualTo("done");
        assertThat(maxActive).hasValue(1);
    }

    @Test
    void structuredOutputCancellationOverloadsHonorCancelledTokens() {
        CancellationToken cancelled = new CancellationToken();
        cancelled.cancel();
        FauxChatModel classModel = new FauxChatModel();
        assertThatThrownBy(() -> classModel.complete(Prompt.of("go"), ChatOptions.defaults(), cancelled, Empty.class))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        assertThat(classModel.requests()).isEmpty();

        FauxChatModel tokenModel = new FauxChatModel();
        assertThatThrownBy(() -> tokenModel.complete(
                        Prompt.of("go"), ChatOptions.defaults(), cancelled, TypeToken.of(Empty.class)))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        assertThat(tokenModel.requests()).isEmpty();
    }

    @Test
    void structuredOutputRetriesAndNeverMasksProviderOrTimeoutErrors() {
        // 1. NATIVE retry
        FauxChatModel retryModel =
                new FauxChatModel().enqueueText("bad").enqueueText("{\"vendor\":\"Acme\",\"total\":19.5}");
        AgentResponse.Structured<Invoice> nativeRes = Agent.of(retryModel).run("extract", Invoice.class);
        assertThat(nativeRes.value()).isEqualTo(new Invoice("Acme", 19.5, Optional.empty()));
        assertThat(nativeRes.response().turns()).isEqualTo(2);

        // 2. FINAL_TOOL when tools active
        FauxChatModel toolModel = new FauxChatModel()
                .enqueueToolCall(
                        "c1", StructuredOutput.TOOL_NAME, Map.of("vendor", "Beta", "total", 50.0, "note", "ok"));
        Agent withTools = Agent.builder(toolModel)
                .tool(AgentTool.of("noop", "Noop", Empty.class, (in, ctx) -> ToolResult.text("ok")))
                .build();
        assertThat(withTools.run("extract", Invoice.class).value())
                .isEqualTo(new Invoice("Beta", 50.0, Optional.of("ok")));

        // 3. Provider/TIMEOUT error must propagate as-is, never masked as INVALID_JSON
        FauxChatModel timeoutModel = new FauxChatModel().onRequest((ctx, opts) -> {
            throw new JiException(JiException.Code.TIMEOUT, "provider timeout");
        });
        assertThatThrownBy(() -> Agent.of(timeoutModel).run("extract", Invoice.class))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.TIMEOUT);
    }

    @Test
    void guardsAbortContractSteeringAndSubagentUsageRollUp() throws Exception {
        // 1. Budget guardrails (maxTurns & runTimeout)
        FauxChatModel loopModel = new FauxChatModel()
                .onRequest((c, o) -> new FauxChatModel()
                        .enqueueToolCall("c", "noop", Map.of())
                        .complete(c, o, io.github.bubbletea007.ji.ai.CancellationToken.none()));
        Agent capped = Agent.builder(loopModel)
                .tool(AgentTool.of("noop", "Noop", Empty.class, (in, ctx) -> ToolResult.text("ok")))
                .maxTurns(2)
                .build();
        assertThatThrownBy(() -> capped.run("loop"))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.BUDGET_EXCEEDED);

        // 2. Abort during tool commits skipped ToolResult entries & emits paired AgentFailed
        CountDownLatch started = new CountDownLatch(1);
        AgentTool<Empty> slow = AgentTool.of("slow", "Wait", Empty.class, (in, ctx) -> {
            started.countDown();
            while (!ctx.cancellation().isCancelled()) Thread.sleep(10);
            ctx.cancellation().throwIfCancelled();
            return ToolResult.text("done");
        });
        Agent abortAgent = Agent.builder(new FauxChatModel().enqueueToolCall("c1", "slow", Map.of()))
                .tool(slow)
                .build();
        List<AgentEvent> abortEvents = new CopyOnWriteArrayList<>();
        try (AgentSession session = abortAgent.newSession("abort-1")) {
            var future = session.stream("go").onEvent(abortEvents::add).completeAsync();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            future.cancel(true);
            session.waitForIdle();
            assertThat(session.messages()).anyMatch(m -> m instanceof Message.ToolResult tr && tr.isError());
            assertThat(abortEvents).anyMatch(AgentEvent.AgentFailed.class::isInstance);
            assertThat(abortEvents).noneMatch(AgentEvent.AgentEnd.class::isInstance);
        }

        // 3. ONE_AT_A_TIME steering resume + subagent asTool usage roll-up
        FauxChatModel steerModel =
                new FauxChatModel().enqueueText("Init").enqueueText("S1").enqueueText("S2");
        try (AgentSession session = Agent.of(steerModel).newSession("steer-1")) {
            session.steeringMode(AgentSession.QueueMode.ONE_AT_A_TIME);
            session.run("Hello");
            session.steer("Steer 1");
            session.steer("Steer 2");
            AgentResponse resumed = session.resume().complete();
            assertThat(resumed.text()).isEqualTo("S2");
            assertThat(resumed.turns()).isEqualTo(2);
        }

        Agent child = Agent.of(new FauxChatModel().enqueueText("Child 42"));
        Agent parent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("c1", "research", Map.of("task", "find"))
                        .enqueueText("Parent 42"))
                .tool(child.asTool("research", "Delegate"))
                .build();
        assertThat(parent.run("go").usage().totalTokens()).isEqualTo(45);
    }

    @Test
    void toBuilderDerivesImmutableAgentAndRunContextPropagatesAcrossParallelVirtualThreads() {
        FauxChatModel modelA = new FauxChatModel().enqueueText("A");
        FauxChatModel modelB = new FauxChatModel().enqueueText("B");
        AgentTool<Empty> keep = AgentTool.of("keep", "Keep", Empty.class, (in, ctx) -> ToolResult.text("ok"));
        AgentTool<Empty> drop = AgentTool.of("drop", "Drop", Empty.class, (in, ctx) -> ToolResult.text("drop"));

        Agent base = Agent.builder(modelA)
                .systemPrompt("Base")
                .tools(keep, drop)
                .maxTurns(10)
                .build();
        Agent derived =
                base.toBuilder().model(modelB).removeTool("drop").maxTurns(3).build();

        assertThat(base.model()).isSameAs(modelA);
        assertThat(base.tools()).extracting(AgentTool::name).containsExactly("keep", "drop");
        assertThat(derived.model()).isSameAs(modelB);
        assertThat(derived.tools()).extracting(AgentTool::name).containsExactly("keep");
        assertThat(derived.maxTurns()).isEqualTo(3);

        // RunContext propagates identically across Run -> Turn -> Model -> parallel Tool virtual threads without
        // ThreadLocal.
        RunContext.Key<String> traceKey = RunContext.Key.of("traceId");
        CopyOnWriteArrayList<String> seenInTools = new CopyOnWriteArrayList<>();
        AgentTool<Empty> t1 = AgentTool.of("t1", "T1", Empty.class, (in, ctx) -> {
            seenInTools.add("t1:" + ctx.runContext().get(traceKey));
            return ToolResult.text("ok1");
        });
        AgentTool<Empty> t2 = AgentTool.of("t2", "T2", Empty.class, (in, ctx) -> {
            seenInTools.add("t2:" + ctx.runContext().get(traceKey));
            return ToolResult.text("ok2");
        });
        Message.Assistant twoCalls = new Message.Assistant(
                List.of(Content.toolCall("c1", "t1", Map.of()), Content.toolCall("c2", "t2", Map.of())),
                "faux",
                "faux-model",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
        Agent ctxAgent = Agent.builder(new FauxChatModel().enqueue(twoCalls).enqueueText("done"))
                .tools(t1, t2)
                .interceptor(AgentInterceptor.beforeRun(call -> {
                    call.context().set(traceKey, "req-99");
                    return call;
                }))
                .build();
        assertThat(ctxAgent.run("go").text()).isEqualTo("done");
        assertThat(seenInTools).containsExactlyInAnyOrder("t1:req-99", "t2:req-99");
    }

    @Test
    void nativeHandoffTransfersControlWithStickySessionCyclicGraphInputFilterAndBudgetGuard() {
        FauxChatModel triageModel =
                new FauxChatModel().enqueueToolCall("h1", "transfer_to_billing", Map.of("reason", "duplicate charge"));
        FauxChatModel billingModel =
                new FauxChatModel().enqueueText("Please share your invoice ID.").enqueueText("Refunded invoice #42.");

        AtomicReference<Agent> triageRef = new AtomicReference<>();
        Agent billing = Agent.builder(billingModel)
                .systemPrompt("Billing specialist")
                .tool(Handoff.to("transfer_to_triage", "Return to triage", triageRef::get))
                .build();
        Agent triage = Agent.builder(triageModel)
                .systemPrompt("Triage desk")
                .tool(Handoff.builder("transfer_to_billing", "Route to billing", billing)
                        .inputFilter(msgs -> msgs.subList(Math.max(0, msgs.size() - 3), msgs.size()))
                        .build())
                .build();
        triageRef.set(triage);

        List<AgentEvent.Handoff> handoffs = new ArrayList<>();
        List<AgentEvent> observed = new ArrayList<>();

        try (AgentSession session = triage.newSession("ho-1")) {
            // Turn 1: triage transfers control to billing within a single unified AgentResponse.
            AgentResponse turn1 = session.stream("I was charged twice")
                    .onHandoff(handoffs::add)
                    .onEvent(observed::add)
                    .complete();
            assertThat(turn1.text()).isEqualTo("Please share your invoice ID.");
            assertThat(turn1.turns()).isEqualTo(2);
            assertThat(session.agent()).isSameAs(billing);
            assertThat(handoffs).singleElement().satisfies(e -> {
                assertThat(e.from()).isSameAs(triage);
                assertThat(e.to()).isSameAs(billing);
                assertThat(e.reason()).isEqualTo("duplicate charge");
                assertThat(e.handoffCount()).isEqualTo(1);
            });
            // Single outer AgentStart & single outer AgentEnd contract.
            assertThat(observed.stream()
                            .filter(AgentEvent.AgentStart.class::isInstance)
                            .count())
                    .isEqualTo(1);
            assertThat(observed.stream()
                            .filter(AgentEvent.AgentEnd.class::isInstance)
                            .count())
                    .isEqualTo(1);

            // Turn 2: sticky routing goes directly to billing without hitting triage again.
            AgentResponse turn2 = session.run("Invoice #42");
            assertThat(turn2.text()).isEqualTo("Refunded invoice #42.");
            assertThat(triageModel.requests()).hasSize(1);
            assertThat(billingModel.requests()).hasSize(2);

            // Reset restores entry agent back to triage.
            assertThat(session.reset()).isTrue();
            assertThat(session.agent()).isSameAs(triage);
        }

        // Ping-pong loop exceeds maxHandoffs and throws BUDGET_EXCEEDED.
        FauxChatModel pingA = new FauxChatModel()
                .onRequest((c, o) -> new FauxChatModel()
                        .enqueueToolCall("a", "to_b", Map.of())
                        .complete(c, o, io.github.bubbletea007.ji.ai.CancellationToken.none()));
        FauxChatModel pingB = new FauxChatModel()
                .onRequest((c, o) -> new FauxChatModel()
                        .enqueueToolCall("b", "to_a", Map.of())
                        .complete(c, o, io.github.bubbletea007.ji.ai.CancellationToken.none()));
        AtomicReference<Agent> aRef = new AtomicReference<>();
        Agent agentB =
                Agent.builder(pingB).tool(Handoff.to("to_a", "To A", aRef::get)).build();
        Agent agentA = Agent.builder(pingA)
                .tool(Handoff.to("to_b", "To B", agentB))
                .maxHandoffs(2)
                .build();
        aRef.set(agentA);

        assertThatThrownBy(() -> agentA.run("ping"))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.BUDGET_EXCEEDED);
    }

    @Test
    void segmentedBarrierAndDidYouMeanToolSuggestionHold() {
        CountDownLatch bothReadsEntered = new CountDownLatch(2);
        AtomicBoolean readsOverlapped = new AtomicBoolean();
        AtomicInteger active = new AtomicInteger();
        AgentTool<Empty> r1 = AgentTool.of("read_one", "R1", Empty.class, (in, ctx) -> {
            active.incrementAndGet();
            bothReadsEntered.countDown();
            try {
                if (bothReadsEntered.await(2, TimeUnit.SECONDS)) readsOverlapped.set(true);
            } finally {
                active.decrementAndGet();
            }
            return ToolResult.text("r1");
        });
        AgentTool<Empty> r2 = AgentTool.of("read_two", "R2", Empty.class, (in, ctx) -> {
            active.incrementAndGet();
            bothReadsEntered.countDown();
            try {
                if (bothReadsEntered.await(2, TimeUnit.SECONDS)) readsOverlapped.set(true);
            } finally {
                active.decrementAndGet();
            }
            return ToolResult.text("r2");
        });
        AgentTool<Empty> seqWrite = AgentTool.of("apply_edit", "Edit", Empty.class, (in, ctx) -> {
                    assertThat(active.get()).isZero(); // barrier: parallel segment already completed!
                    return ToolResult.text("edited");
                })
                .sequential();
        AtomicInteger destructiveActive = new AtomicInteger();
        AtomicBoolean destructiveOverlapped = new AtomicBoolean();
        AgentTool<Empty> destructiveDrop = AgentTool.of("drop_table", "Drop", Empty.class, (in, ctx) -> {
                    if (destructiveActive.incrementAndGet() > 1) destructiveOverlapped.set(true);
                    try {
                        Thread.sleep(25);
                    } finally {
                        destructiveActive.decrementAndGet();
                    }
                    return ToolResult.text("dropped");
                })
                .destructive();

        Agent segAgent = Agent.builder(new FauxChatModel()
                        .enqueue(new Message.Assistant(
                                List.of(
                                        Content.toolCall("a", "read_one", Map.of()),
                                        Content.toolCall("b", "read_two", Map.of()),
                                        Content.toolCall("c", "apply_edit", Map.of()),
                                        Content.toolCall("d1", "drop_table", Map.of()),
                                        Content.toolCall("d2", "drop_table", Map.of()),
                                        Content.toolCall("e", "read_on", Map.of())),
                                "faux",
                                "faux-model",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null))
                        .enqueueText("done"))
                .tools(r1, r2, seqWrite, destructiveDrop)
                .build();
        AgentResponse segRes = segAgent.run("run batch");
        assertThat(readsOverlapped.get()).isTrue();
        assertThat(destructiveOverlapped.get()).isFalse();
        assertThat(segRes.text()).isEqualTo("done");
        assertThat(segRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr
                        && tr.isError()
                        && tr.text().contains("Did you mean: \"read_one\""));
    }

    @Test
    void composedNonToolInterceptorsPreserveConcurrencyLimitAndCancellation() throws Exception {
        AgentInterceptor nonTool = AgentInterceptor.beforeRun(call -> call)
                .andThen(Interceptors.softLanding(5, null))
                .andThen(Interceptors.escalateModel(new FauxChatModel(), 2));
        AgentInterceptor limiter = Interceptors.limitToolConcurrency(1);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AgentInterceptor.ToolCall firstCall = new AgentInterceptor.ToolCall(
                new CallMeta("s1", 1, null, new RunContext(), null),
                null,
                Content.toolCall("c1", "slow", Map.of()),
                null,
                Map.of(),
                null);
        Thread holder = Thread.ofVirtual()
                .start(() -> limiter.interceptTool(firstCall, c -> {
                    firstEntered.countDown();
                    try {
                        releaseFirst.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolResult.text("done");
                }));

        assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();
        try (CancellationToken cancel = new CancellationToken()) {
            AgentInterceptor.ToolCall blockedCall = new AgentInterceptor.ToolCall(
                    new CallMeta("s1", 1, cancel, new RunContext(), null),
                    null,
                    Content.toolCall("c2", "slow", Map.of()),
                    null,
                    Map.of(),
                    null);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch waiterDone = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> {
                try {
                    limiter.interceptTool(blockedCall, c -> ToolResult.text("should not run"));
                } catch (Throwable t) {
                    failure.set(t);
                } finally {
                    waiterDone.countDown();
                }
            });
            Thread.sleep(30);
            cancel.cancel();
            assertThat(waiterDone.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get())
                    .isInstanceOf(JiException.class)
                    .extracting(e -> ((JiException) e).code())
                    .isEqualTo(JiException.Code.ABORTED);
        } finally {
            releaseFirst.countDown();
            holder.join(2_000);
        }
    }

    @Test
    void agentSessionConcurrentSteerFollowUpAndAbortStayConsistent() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        AgentTool<Empty> slowTool = AgentTool.of("wait_op", "Wait", Empty.class, (in, ctx) -> {
            toolEntered.countDown();
            while (!ctx.cancellation().isCancelled()) Thread.sleep(10);
            ctx.cancellation().throwIfCancelled();
            return ToolResult.text("never");
        });
        FauxChatModel model =
                new FauxChatModel().enqueueToolCall("c1", "wait_op", Map.of()).enqueueText("Recovered cleanly");
        Agent agent = Agent.builder(model).tool(slowTool).build();

        try (AgentSession session = agent.newSession("race-1")) {
            var running = session.stream("start").completeAsync();
            assertThat(toolEntered.await(2, TimeUnit.SECONDS)).isTrue();

            session.steer("change direction");
            session.followUp("and summarize");
            session.abort();
            session.waitForIdle();

            assertThatThrownBy(() -> running.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(JiException.class);
            assertThat(session.isRunning()).isFalse();
            assertThat(session.hasQueuedMessages()).isTrue();
            session.clearAllQueues();
            assertThat(session.hasQueuedMessages()).isFalse();

            // Session remains cleanly reusable after an aborted run with queued messages.
            AgentResponse next = session.resume().complete();
            assertThat(next.text()).isEqualTo("Recovered cleanly");
        }
    }

    @Test
    void refusalStopsRunWithoutDrainingFollowUpAndSkipsStructuredOutputRetries() {
        Message.Assistant refusal = new Message.Assistant(
                List.of(Content.text("I cannot fulfill this request.")),
                "test",
                "m",
                Usage.ZERO,
                StopReason.REFUSAL,
                "Safety refusal");

        // 1. Run stops immediately on REFUSAL without draining queued followUp messages.
        FauxChatModel sessionModel = new FauxChatModel().enqueue(refusal).enqueueText("should-never-run");
        try (AgentSession session = Agent.of(sessionModel).newSession("refusal-1")) {
            session.followUp("ignored follow-up");
            AgentResponse res = session.run("unsafe request");
            assertThat(res.stopReason()).isEqualTo(StopReason.REFUSAL);
            assertThat(res.isRefusal()).isTrue();
            assertThat(res.isError()).isFalse();
            assertThat(sessionModel.requests()).hasSize(1);
            assertThat(session.hasQueuedMessages()).isTrue();
        }

        // 2. StructuredOutput does not send corrective JSON retries on REFUSAL and surfaces GUARDRAIL error.
        record Output(String answer) {}
        FauxChatModel structuredModel = new FauxChatModel().enqueue(refusal).enqueueText("{\"answer\":\"never\"}");
        assertThatThrownBy(() -> Agent.of(structuredModel).run("unsafe request", Output.class))
                .isInstanceOfSatisfying(JiException.class, e -> {
                    assertThat(e.code()).isEqualTo(JiException.Code.GUARDRAIL);
                    assertThat(e.getMessage()).contains("Safety refusal");
                });
        assertThat(structuredModel.requests()).hasSize(1);
    }

    @Test
    void executorOnErrorUntrustedAnnotationsAndCancellationSubscriptionWorkTogether() throws Exception {
        // 1. Custom executor runs completeAsync and parallel tools with propagated thread context.
        ThreadLocal<String> tenant = new ThreadLocal<>();
        AtomicInteger dispatched = new AtomicInteger();
        java.util.concurrent.Executor propagating = task -> {
            dispatched.incrementAndGet();
            String captured = tenant.get();
            Thread.ofVirtual().start(() -> {
                tenant.set(captured);
                try {
                    task.run();
                } finally {
                    tenant.remove();
                }
            });
        };
        List<String> seenTenants = new CopyOnWriteArrayList<>();
        AgentTool<Map<String, Object>> checkTenant = AgentTool.ofMap(
                "check_tenant", "Check tenant", io.github.bubbletea007.ji.ai.Schema.emptyObject(), (args, ctx) -> {
                    seenTenants.add(String.valueOf(tenant.get()));
                    return ToolResult.text("ok");
                });
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                Content.toolCall("tc1", "check_tenant", Map.of()),
                                Content.toolCall("tc2", "check_tenant", Map.of())),
                        "faux",
                        "faux-model",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(checkTenant)
                .executor(propagating)
                .onError(errors::add)
                .onEvent(ev -> {
                    if (ev instanceof AgentEvent.AgentStart) throw new IllegalStateException("listener boom");
                })
                .build();

        tenant.set("acme");
        try {
            AgentResponse res = agent.stream("go").completeAsync().get(5, TimeUnit.SECONDS);
            assertThat(res.text()).isEqualTo("done");
        } finally {
            tenant.remove();
        }
        assertThat(dispatched.get()).isGreaterThanOrEqualTo(3);
        assertThat(seenTenants).containsExactly("acme", "acme");
        assertThat(errors).hasSize(1);
        assertThat(errors.getFirst()).hasMessage("listener boom");

        // 2. Untrusted annotations do not opt into read-only caching.
        AtomicInteger calls = new AtomicInteger();
        AgentTool<Map<String, Object>> untrustedReadOnly = AgentTool.ofMap(
                        "remote_read",
                        "Remote read",
                        io.github.bubbletea007.ji.ai.Schema.emptyObject(),
                        (args, ctx) -> ToolResult.text("v" + calls.incrementAndGet()))
                .withMetadata(
                        new AgentTool.Metadata(AgentTool.Annotations.UNTRUSTED, AgentTool.Exposure.DIRECT, List.of()));
        FauxChatModel cacheModel = new FauxChatModel()
                .enqueueToolCall("c1", "remote_read", Map.of())
                .enqueueToolCall("c2", "remote_read", Map.of())
                .enqueueText("finished");
        Agent.builder(cacheModel)
                .tool(untrustedReadOnly)
                .interceptor(Interceptors.cacheReadOnlyTools(Duration.ofMinutes(1), 16))
                .build()
                .run("read twice");
        assertThat(calls.get()).isEqualTo(2);

        // 3. CancellationToken.onCancel returns idempotent Subscription; close() still detaches without cancelling.
        CancellationToken parent = new CancellationToken();
        AtomicInteger fired = new AtomicInteger();
        CancellationToken.Subscription sub = parent.onCancel(fired::incrementAndGet);
        sub.close();
        sub.close();
        parent.cancel();
        assertThat(fired.get()).isZero();

        CancellationToken child = CancellationToken.withTimeout(Duration.ofSeconds(10));
        AtomicInteger timeoutFired = new AtomicInteger();
        child.onCancel(timeoutFired::incrementAndGet);
        child.close();
        assertThat(child.isCancelled()).isFalse();
        assertThat(timeoutFired.get()).isZero();
    }

    @Test
    void rejectedParallelToolSubmissionDegradesToToolErrorWithoutHanging() {
        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("c1", "first", Map.of()), Content.toolCall("c2", "second", Map.of())),
                        "faux",
                        "faux-model",
                        new Usage(1, 1, 0, 0, 0, 2),
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        AgentTool<Map<String, Object>> first = AgentTool.ofMap(
                "first", "First", io.github.bubbletea007.ji.ai.Schema.emptyObject(), (a, c) -> ToolResult.text("one"));
        AgentTool<Map<String, Object>> second = AgentTool.ofMap(
                "second",
                "Second",
                io.github.bubbletea007.ji.ai.Schema.emptyObject(),
                (a, c) -> ToolResult.text("two"));
        AtomicInteger submissions = new AtomicInteger();
        Executor rejecting = task -> {
            if (submissions.getAndIncrement() == 0) {
                Agent.DEFAULT_EXECUTOR.execute(task);
            } else {
                throw new RejectedExecutionException("saturated");
            }
        };
        List<AgentEvent> events = new CopyOnWriteArrayList<>();

        AgentResponse response = Agent.builder(model)
                .tools(first, second)
                .executor(rejecting)
                .onEvent(events::add)
                .build()
                .run("go");

        assertThat(response.text()).isEqualTo("done");
        List<String> started = events.stream()
                .filter(AgentEvent.ToolExecutionStart.class::isInstance)
                .map(e -> ((AgentEvent.ToolExecutionStart) e).toolCall().id())
                .toList();
        List<String> ended = events.stream()
                .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                .map(e -> ((AgentEvent.ToolExecutionEnd) e).toolCall().id())
                .toList();
        assertThat(started).hasSize(2);
        assertThat(ended).containsExactlyInAnyOrderElementsOf(started);
    }

    @Test
    void rejectedToolSubmissionIsReportedAsSkippedResult() {
        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                io.github.bubbletea007.ji.ai.Content.toolCall("c1", "read_remote", Map.of()),
                                io.github.bubbletea007.ji.ai.Content.toolCall("c2", "read_remote", Map.of())),
                        "faux",
                        "faux-model",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        AtomicInteger invocations = new AtomicInteger();
        AgentTool<Map<String, Object>> tool = AgentTool.ofMap(
                        "read_remote", "Read", io.github.bubbletea007.ji.ai.Schema.emptyObject(), (a, c) -> {
                            invocations.incrementAndGet();
                            return ToolResult.text("ok");
                        })
                .readOnly();
        Executor rejecting = task -> {
            throw new RejectedExecutionException("no capacity");
        };
        List<AgentEvent> events = new CopyOnWriteArrayList<>();

        AgentResponse response = Agent.builder(model)
                .tool(tool)
                .executor(rejecting)
                .onEvent(events::add)
                .build()
                .run("go");

        assertThat(response.text()).isEqualTo("done");
        assertThat(invocations.get()).isZero();
        List<ToolResult> results = events.stream()
                .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                .map(e -> ((AgentEvent.ToolExecutionEnd) e).result())
                .toList();
        assertThat(results).hasSize(2);
        assertThat(results).allSatisfy(result -> assertThat(result.isError()).isTrue());
        assertThat(results).allSatisfy(result -> assertThat(result.text()).contains("Executor rejected tool task"));
    }

    @Test
    void rejectedAsyncExecutorCompletesFutureExceptionallyWithoutCancellingParent() {
        Executor rejecting = task -> {
            throw new RejectedExecutionException("no capacity");
        };
        CancellationToken parent = new CancellationToken();
        Agent agent = Agent.builder(new FauxChatModel().enqueueText("never"))
                .executor(rejecting)
                .build();

        CompletableFuture<AgentResponse> future =
                agent.stream("go").cancellation(parent).completeAsync();

        assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class)
                .hasCauseInstanceOf(RejectedExecutionException.class);
        assertThat(parent.isCancelled()).isFalse();
    }

    @Test
    void rejectedParallelGuardExecutorFallsBackSynchronouslyAndShortCircuitsViolations() {
        FauxChatModel blockedModel = new FauxChatModel().enqueueText("should-not-run");
        Executor rejecting = task -> {
            throw new RejectedExecutionException("no capacity");
        };
        Agent blocked = Agent.builder(blockedModel)
                .executor(rejecting)
                .interceptor(Interceptors.parallelGuard(call -> "blocked"))
                .build();

        assertThatThrownBy(() -> blocked.run("go"))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.GUARDRAIL));
        assertThat(blockedModel.requests()).isEmpty();

        FauxChatModel safeModel = new FauxChatModel().enqueueText("ok");
        Agent healthy = Agent.builder(safeModel)
                .executor(rejecting)
                .interceptor(Interceptors.parallelGuard(call -> null))
                .build();

        assertThat(healthy.run("go").text()).isEqualTo("ok");
        assertThat(safeModel.requests()).hasSize(1);
    }

    @Test
    void stateListenerFailuresAreReportedThroughAgentOnError() {
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Agent agent = Agent.builder(new FauxChatModel().enqueueText("ok"))
                .onError(errors::add)
                .build();
        AgentSession session = agent.newSession();
        try {
            session.onStateChange((previous, next) -> {
                throw new IllegalStateException("state boom");
            });

            session.setModel(new FauxChatModel());

            assertThat(errors).hasSize(1);
            assertThat(errors.getFirst()).hasMessage("state boom");
        } finally {
            session.close();
        }
    }

    record ExtractedItem(String title) {}

    @Test
    void handoffLocksOuterRunPolicyAndExecutorAgainstSpecialistDowngrade() {
        AtomicInteger rootExecutorRuns = new AtomicInteger();
        Executor rootExecutor = task -> {
            rootExecutorRuns.incrementAndGet();
            Thread.ofVirtual().start(task);
        };
        FauxChatModel specialistModel = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                io.github.bubbletea007.ji.ai.Content.toolCall("t1", "read_a", Map.of()),
                                io.github.bubbletea007.ji.ai.Content.toolCall("t2", "read_a", Map.of())),
                        "faux",
                        "spec",
                        new Usage(10, 5, 0, 0, 0, 15),
                        StopReason.TOOL_USE,
                        null))
                .enqueue(new Message.Assistant(
                        List.of(io.github.bubbletea007.ji.ai.Content.toolCall("t3", "read_a", Map.of())),
                        "faux",
                        "spec",
                        new Usage(10, 5, 0, 0, 0, 15),
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("never reached");
        Agent specialist = Agent.builder(specialistModel)
                .tool(AgentTool.of("read_a", "Read A", () -> ToolResult.text("ok"))
                        .readOnly())
                .maxTurns(100)
                .maxTotalTokens(0)
                .build();

        FauxChatModel rootModel =
                new FauxChatModel().enqueueToolCall("h1", "to_specialist", Map.of("reason", "delegate"));
        Agent root = Agent.builder(rootModel)
                .tool(Handoff.to("to_specialist", "Delegate", specialist))
                .maxTurns(2)
                .executor(rootExecutor)
                .build();

        assertThatThrownBy(() -> root.run("go"))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.BUDGET_EXCEEDED))
                .hasMessageContaining("maxTurns (2)");
        assertThat(rootExecutorRuns.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void structuredOutputToolExemptsInternalToolFromApprovalAndToolPolicy() {
        AtomicInteger approvalsPrompted = new AtomicInteger();
        FauxChatModel model =
                new FauxChatModel().enqueueToolCall("s1", "ji_structured_output", Map.of("title", "Clean"));
        Agent agent = Agent.builder(model)
                .tool(AgentTool.of("noop", "No-op", () -> ToolResult.text("ok")))
                .interceptor(Approval.builder((req, cancel) -> {
                            approvalsPrompted.incrementAndGet();
                            return Approval.Decision.denied("should never prompt for structured output");
                        })
                        .forAllTools()
                        .build())
                .interceptor(Interceptors.toolPolicy((call, done) -> false, "blocked"))
                .build();

        AgentResponse.Structured<ExtractedItem> res = agent.stream("extract").complete(ExtractedItem.class);
        assertThat(res.value()).isEqualTo(new ExtractedItem("Clean"));
        assertThat(approvalsPrompted.get()).isZero();
    }

    @Test
    void waitForIdleWaitsForMutatingOwnerAndAvoidsSelfDeadlock() throws Exception {
        Agent agent = Agent.of(new FauxChatModel());
        try (AgentSession session = agent.newSession("wait-idle-mutating")) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean ownerReturned = new AtomicBoolean();
            Thread owner = new Thread(() -> session.withExclusiveAccess(() -> {
                entered.countDown();
                session.waitForIdle();
                ownerReturned.set(true);
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            owner.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean waiterReturned = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                session.waitForIdle();
                waiterReturned.set(true);
            });
            waiter.start();
            Thread.sleep(200);
            assertThat(ownerReturned.get()).isTrue();
            assertThat(waiterReturned.get()).isFalse();
            release.countDown();
            waiter.join(5_000);
            owner.join(5_000);
            assertThat(waiterReturned.get()).isTrue();
        }
    }

    @Test
    void midBatchSteeringSkipsRemainingSequentialToolsAndReportsNextTurn() {
        List<String> executed = new ArrayList<>();
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
        AgentTool<Empty> t1 = AgentTool.of("t1", "First", Empty.class, (in, ctx) -> {
                    executed.add("t1");
                    sessionRef.get().steer("switch plan");
                    return ToolResult.text("ok1");
                })
                .sequential();
        AgentTool<Empty> t2 = AgentTool.of("t2", "Second", Empty.class, (in, ctx) -> {
                    executed.add("t2");
                    return ToolResult.text("ok2");
                })
                .sequential();
        AgentTool<Empty> t3 = AgentTool.of("t3", "Third", Empty.class, (in, ctx) -> {
                    executed.add("t3");
                    return ToolResult.text("ok3");
                })
                .sequential();

        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                Content.toolCall("c1", "t1", Map.of()),
                                Content.toolCall("c2", "t2", Map.of()),
                                Content.toolCall("c3", "t3", Map.of())),
                        "faux",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("switched");

        Agent agent = Agent.builder(model).tool(t1).tool(t2).tool(t3).build();
        List<AgentEvent> events = new ArrayList<>();
        try (AgentSession session = agent.newSession("mid-batch-seq")) {
            sessionRef.set(session);
            AgentResponse res = session.stream("go").onEvent(events::add).complete();
            assertThat(res.text()).isEqualTo("switched");
            assertThat(executed).containsExactly("t1");

            List<Message.ToolResult> results = session.messages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .toList();
            assertThat(results).hasSize(3);
            assertThat(results.get(0).isError()).isFalse();
            assertThat(results.get(1).isError()).isTrue();
            assertThat(results.get(1).text()).contains("Skipped due to queued user message.");
            assertThat(results.get(2).isError()).isTrue();
            assertThat(results.get(2).text()).contains("Skipped due to queued user message.");

            assertThat(events.stream()
                            .filter(AgentEvent.ToolExecutionStart.class::isInstance)
                            .count())
                    .isEqualTo(3);
            assertThat(events.stream()
                            .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                            .count())
                    .isEqualTo(3);

            assertThat(model.requests().get(1).prompt().messages())
                    .anyMatch(m -> m instanceof Message.User u && "switch plan".equals(u.text()));
        }
    }

    @Test
    void midBatchSteeringSkipsSubsequentParallelBarrierSegments() {
        List<String> executed = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
        AgentTool<Empty> read1 = AgentTool.of("read1", "Read 1", Empty.class, (in, ctx) -> {
                    executed.add("read1");
                    sessionRef.get().steer("stop before writes");
                    return ToolResult.text("r1");
                })
                .readOnly();
        AgentTool<Empty> read2 = AgentTool.of("read2", "Read 2", Empty.class, (in, ctx) -> {
                    executed.add("read2");
                    return ToolResult.text("r2");
                })
                .readOnly();
        AgentTool<Empty> write1 = AgentTool.of("write1", "Write 1", Empty.class, (in, ctx) -> {
                    executed.add("write1");
                    return ToolResult.text("w1");
                })
                .sequential();
        AgentTool<Empty> write2 = AgentTool.of("write2", "Write 2", Empty.class, (in, ctx) -> {
                    executed.add("write2");
                    return ToolResult.text("w2");
                })
                .sequential();

        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                Content.toolCall("r1", "read1", Map.of()),
                                Content.toolCall("r2", "read2", Map.of()),
                                Content.toolCall("w1", "write1", Map.of()),
                                Content.toolCall("w2", "write2", Map.of())),
                        "faux",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("stopped");

        Agent agent = Agent.builder(model)
                .tool(read1)
                .tool(read2)
                .tool(write1)
                .tool(write2)
                .build();
        try (AgentSession session = agent.newSession("mid-batch-par")) {
            sessionRef.set(session);
            AgentResponse res = session.run("go");
            assertThat(res.text()).isEqualTo("stopped");
            assertThat(executed).containsExactlyInAnyOrder("read1", "read2");

            List<Message.ToolResult> results = session.messages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .toList();
            assertThat(results).hasSize(4);
            assertThat(results.get(2).isError()).isTrue();
            assertThat(results.get(2).text()).contains("Skipped due to queued user message.");
            assertThat(results.get(3).isError()).isTrue();
            assertThat(results.get(3).text()).contains("Skipped due to queued user message.");

            assertThat(model.requests().get(1).prompt().messages())
                    .anyMatch(m -> m instanceof Message.User u && "stop before writes".equals(u.text()));
        }
    }

    @Test
    void oneAtATimeSteeringDoesNotStarveFirstToolAndDurableResumeRunsApprovedCall() {
        // 1. ONE_AT_A_TIME with 2 queued steering messages still executes tool #0 of turn 1
        List<String> executed = new ArrayList<>();
        AgentTool<Empty> single = AgentTool.of("single", "Single", Empty.class, (in, ctx) -> {
            executed.add("single");
            return ToolResult.text("done");
        });
        FauxChatModel steerModel = new FauxChatModel()
                .enqueueText("init")
                .enqueueToolCall("c1", "single", Map.of())
                .enqueueText("after-s1-and-s2");
        try (AgentSession session =
                Agent.builder(steerModel).tool(single).build().newSession("no-starve")) {
            session.steeringMode(AgentSession.QueueMode.ONE_AT_A_TIME);
            session.run("start");
            session.steer("S1");
            session.steer("S2");
            assertThat(session.resume().complete().text()).isEqualTo("after-s1-and-s2");
            assertThat(executed).containsExactly("single");
            assertThat(session.hasQueuedMessages()).isFalse();
            assertThat(steerModel.requests().get(2).prompt().messages())
                    .anyMatch(m -> m instanceof Message.User u && "S2".equals(u.text()));
        }

        // 2. Durable resume with queued steering executes approved calls before draining steering next turn
        List<String> approvedRuns = new ArrayList<>();
        AgentTool<Empty> d1 = AgentTool.of("d1", "Danger 1", Empty.class, (in, ctx) -> {
                    approvedRuns.add("d1");
                    return ToolResult.text("d1-ok");
                })
                .destructive();
        AgentTool<Empty> d2 = AgentTool.of("d2", "Danger 2", Empty.class, (in, ctx) -> {
                    approvedRuns.add("d2");
                    return ToolResult.text("d2-ok");
                })
                .destructive();
        FauxChatModel durableModel = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("a1", "d1", Map.of()), Content.toolCall("a2", "d2", Map.of())),
                        "faux",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("resumed-and-steered");
        Agent durableAgent = Agent.builder(durableModel)
                .tool(d1)
                .tool(d2)
                .interceptor(Approval.durable().forDestructive().build())
                .build();
        try (io.github.bubbletea007.ji.session.SessionManager mgr = io.github.bubbletea007.ji.session.SessionManager.of(
                        durableAgent, io.github.bubbletea007.ji.session.SessionStore.inMemory());
                AgentSession session = mgr.open("durable-steer")) {
            AgentResponse suspended = session.run("run dangerous");
            assertThat(suspended.suspended()).isTrue();
            session.steer("follow up note");
            AgentResponse resumed = session.resume(AgentSession.ResumeInput.decisions(
                            Map.of("a1", Approval.Decision.approved(), "a2", Approval.Decision.approved())))
                    .complete();
            assertThat(resumed.text()).isEqualTo("resumed-and-steered");
            assertThat(approvedRuns).containsExactly("d1", "d2");
            assertThat(durableModel.requests().get(1).prompt().messages())
                    .anyMatch(m -> m instanceof Message.User u && "follow up note".equals(u.text()));
        }
    }
}
