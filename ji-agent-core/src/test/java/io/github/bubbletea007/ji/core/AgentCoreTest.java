package io.github.bubbletea007.ji.core;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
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
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.ToolDefinition;
import io.github.bubbletea007.ji.ai.Usage;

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
                .guidelines("Use dyn carefully.");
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
        assertThat(model.requests().getFirst().context().systemPrompt()).contains("Use dyn carefully.");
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
                .exposure(AgentTool.Exposure.DEFERRED);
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
        Approval approval = Approval.builder(Approval.viaSignalBus(
                        bus,
                        req -> {
                            seen.set(req);
                            Thread.ofVirtual()
                                    .start(() -> Approval.decide(
                                            bus, req.requestId(), Approval.Decision.deniedAndTerminate("Blocked")));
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
                        .complete(c, o));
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
            AgentResponse resumed = session.resume();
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
    void toBuilderDerivesImmutableAgentAndBuiltInGuardrailsTruncateAndBreakLoops() {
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

        // truncateToolOutput trims giant text while preserving image blocks
        String giant = "H".repeat(200) + "M".repeat(200) + "T".repeat(200);
        AgentTool<Empty> bigTool = AgentTool.of(
                "big",
                "Big",
                Empty.class,
                (in, ctx) -> new ToolResult(
                        List.of(Content.text(giant), Content.image("aW1n", "image/png")), false, false, null, null));
        Agent truncAgent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("c1", "big", Map.of())
                        .enqueueText("done"))
                .tool(bigTool)
                .interceptor(Interceptors.truncateToolOutput(120))
                .build();
        AgentResponse truncRes = truncAgent.run("go");
        Message.ToolResult tr = truncRes.newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(tr.text()).contains("[truncated ").hasSizeLessThanOrEqualTo(120);
        assertThat(tr.content()).anyMatch(Content.Image.class::isInstance);

        // loopGuard allows up to maxRepeats identical calls, then short-circuits; resets cleanly per run
        AtomicInteger calls = new AtomicInteger();
        AgentTool<Empty> ping =
                AgentTool.of("ping", "Ping", Empty.class, (in, ctx) -> ToolResult.text("p" + calls.incrementAndGet()));
        FauxChatModel loopModel = new FauxChatModel()
                .enqueueToolCall("c1", "ping", Map.of())
                .enqueueToolCall("c2", "ping", Map.of())
                .enqueueToolCall("c3", "ping", Map.of())
                .enqueueText("stopped");
        Agent guarded = Agent.builder(loopModel)
                .tool(ping)
                .interceptor(Interceptors.loopGuard(2))
                .build();
        AgentResponse loopRes = guarded.run("loop");
        assertThat(loopRes.text()).isEqualTo("stopped");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(loopRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult r
                        && r.isError()
                        && r.text().contains("Loop guard"));
    }

    @Test
    void handoffTransfersControlWithStickySessionCyclicGraphInputFilterAndBudgetGuard() {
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

        List<Handoff.Event> handoffs = new ArrayList<>();
        List<AgentEvent> observed = new ArrayList<>();
        Handoff.Runner runner = Handoff.from(triage).onHandoff(handoffs::add);

        try (Handoff.Session session = runner.newSession("ho-1")) {
            // Turn 1: triage transfers control to billing within a single unified AgentResponse.
            AgentResponse turn1 =
                    session.stream("I was charged twice").onEvent(observed::add).complete();
            assertThat(turn1.text()).isEqualTo("Please share your invoice ID.");
            assertThat(turn1.turns()).isEqualTo(2);
            assertThat(session.currentAgent()).isSameAs(billing);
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
            assertThat(session.currentAgent()).isSameAs(triage);
        }

        // Ping-pong loop exceeds maxHandoffs and throws BUDGET_EXCEEDED.
        FauxChatModel pingA = new FauxChatModel()
                .onRequest((c, o) -> new FauxChatModel()
                        .enqueueToolCall("a", "to_b", Map.of())
                        .complete(c, o));
        FauxChatModel pingB = new FauxChatModel()
                .onRequest((c, o) -> new FauxChatModel()
                        .enqueueToolCall("b", "to_a", Map.of())
                        .complete(c, o));
        AtomicReference<Agent> aRef = new AtomicReference<>();
        Agent agentB =
                Agent.builder(pingB).tool(Handoff.to("to_a", "To A", aRef::get)).build();
        Agent agentA =
                Agent.builder(pingA).tool(Handoff.to("to_b", "To B", agentB)).build();
        aRef.set(agentA);

        assertThatThrownBy(() -> Handoff.from(agentA).maxHandoffs(2).run("ping"))
                .isInstanceOf(JiException.class)
                .extracting(e -> ((JiException) e).code())
                .isEqualTo(JiException.Code.BUDGET_EXCEEDED);
    }

    @Test
    void eagerToolDispatchOverlapsReadOnlyToolsEnforcesRawBarrierAndPopulatesMetrics() {
        CountDownLatch eagerStarted = new CountDownLatch(1);
        AtomicBoolean readAfterWriteRanDuringStream = new AtomicBoolean();
        AtomicBoolean modelStillStreaming = new AtomicBoolean(true);

        AgentTool<Empty> read1 = AgentTool.of("read_a", "Read A", Empty.class, (in, ctx) -> {
                    eagerStarted.countDown();
                    return ToolResult.text("A-val");
                })
                .readOnly();
        AgentTool<Empty> write = AgentTool.of("write_b", "Write B", Empty.class, (in, ctx) -> ToolResult.text("W-ok"));
        AgentTool<Empty> readAfterWrite = AgentTool.of("read_c", "Read C", Empty.class, (in, ctx) -> {
                    if (modelStillStreaming.get()) readAfterWriteRanDuringStream.set(true);
                    return ToolResult.text("C-val");
                })
                .readOnly();

        AtomicInteger turnCounter = new AtomicInteger();
        ChatModel streamingModel = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("test", "eager-stream");
            }

            @Override
            public Message.Assistant chat(
                    Request req, CancellationToken c, java.util.function.Consumer<AssistantEvent> ev) {
                if (turnCounter.getAndIncrement() == 0) {
                    Content.ToolCall c1 = Content.toolCall("tc1", "read_a", Map.of());
                    Content.ToolCall c2 = Content.toolCall("tc2", "write_b", Map.of());
                    Content.ToolCall c3 = Content.toolCall("tc3", "read_c", Map.of());
                    ev.accept(new AssistantEvent.ToolCallEnd(c1));
                    try {
                        // Proves read_a actually started BEFORE the model finished streaming!
                        assertThat(eagerStarted.await(3, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    ev.accept(new AssistantEvent.ToolCallEnd(c2));
                    ev.accept(new AssistantEvent.ToolCallEnd(c3));
                    modelStillStreaming.set(false);
                    return new Message.Assistant(
                            List.of(c1, c2, c3),
                            "test",
                            "eager-stream",
                            new Usage(20, 10, 80, 0, 0, 110),
                            StopReason.TOOL_USE,
                            null);
                }
                ev.accept(new AssistantEvent.TextDelta("All done"));
                return new Message.Assistant(
                        List.of(Content.text("All done")),
                        "test",
                        "eager-stream",
                        new Usage(10, 5, 90, 0, 0, 105),
                        StopReason.STOP,
                        null);
            }
        };

        List<String> eventOrder = new CopyOnWriteArrayList<>();
        Agent agent = Agent.builder(streamingModel)
                .tools(read1, write, readAfterWrite)
                .build();
        AgentResponse res = agent.stream("go")
                .onEvent(e -> {
                    if (e instanceof AgentEvent.MessageEnd(Message.Assistant ignored)) eventOrder.add("msg_end");
                    if (e instanceof AgentEvent.ToolExecutionStart(var tc, var ignored))
                        eventOrder.add("tool_start:" + tc.name());
                })
                .complete();

        assertThat(res.text()).isEqualTo("All done");
        assertThat(readAfterWriteRanDuringStream.get()).isFalse(); // RAW barrier held!
        assertThat(res.metrics().eagerToolHits()).isEqualTo(1);
        assertThat(res.metrics().toolCalls()).isEqualTo(3);
        assertThat(res.metrics().toolErrors()).isZero();
        assertThat(res.metrics().firstTokenMs()).isGreaterThanOrEqualTo(0);
        assertThat(res.cacheHitRate()).isGreaterThan(0.8);
        // Canonical AgentEvent ordering preserved: MessageEnd always precedes ToolExecutionStart.
        assertThat(eventOrder.indexOf("msg_end")).isLessThan(eventOrder.indexOf("tool_start:read_a"));
    }

    @Test
    void dynamicContextParallelGuardOffloadAndToolSearchWorkEndToEnd() {
        // 1. dynamicContext appends ephemeral tail without mutating systemPrompt or persisting to session history.
        FauxChatModel dynModel = new FauxChatModel().enqueueText("ok1").enqueueText("ok2");
        Agent dynAgent = Agent.builder(dynModel)
                .systemPrompt("Static system")
                .interceptor(Interceptors.dynamicContext(call -> "Now=T" + call.turn()))
                .build();
        try (AgentSession session = dynAgent.newSession("dyn-1")) {
            session.run("hello");
            assertThat(dynModel.requests().getFirst().context().systemPrompt()).isEqualTo("Static system");
            assertThat(dynModel.requests().getFirst().context().messages())
                    .extracting(m -> ((Message.User) m).text())
                    .containsExactly("hello", "Now=T1");
            assertThat(session.messages()).hasSize(2); // dynamicContext NOT persisted!
        }

        // 2. parallelGuard blocks mutating tools before verdict and trips with GUARDRAIL.
        AtomicBoolean writeExecuted = new AtomicBoolean();
        CountDownLatch guardLatch = new CountDownLatch(1);
        AgentTool<Empty> mutating = AgentTool.of("delete_db", "Delete DB", Empty.class, (in, ctx) -> {
            writeExecuted.set(true);
            return ToolResult.text("deleted");
        });
        Agent guardedAgent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("c1", "delete_db", Map.of())
                        .enqueueText("never"))
                .tool(mutating)
                .interceptor(Interceptors.parallelGuard(call -> {
                    guardLatch.await(3, TimeUnit.SECONDS);
                    return "Prompt injection detected";
                }))
                .build();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(40);
            } catch (InterruptedException ignored) {
            }
            guardLatch.countDown();
        });
        assertThatThrownBy(() -> guardedAgent.run("drop everything")).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.GUARDRAIL);
            assertThat(e.getMessage()).contains("Prompt injection detected");
        });
        assertThat(writeExecuted.get()).isFalse();

        // 3. offloadToolOutput persists oversized output via OutputOffloader and preserves locator pointer.
        String huge = "START-" + "X".repeat(400) + "-END";
        Map<String, String> artifactStore = new ConcurrentHashMap<>();
        Agent offloadAgent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("c9", "dump", Map.of())
                        .enqueueText("ok"))
                .tool(AgentTool.of("dump", "Dump", Empty.class, (in, ctx) -> ToolResult.text(huge)))
                .interceptor(Interceptors.offloadToolOutput(120, (call, text) -> {
                    String id = "artifact://" + call.toolCall().name() + "/"
                            + call.toolCall().id();
                    artifactStore.put(id, text);
                    return id;
                }))
                .build();
        AgentResponse offRes = offloadAgent.run("dump");
        Message.ToolResult offTr = offRes.newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(artifactStore).containsEntry("artifact://dump/c9", huge);
        assertThat(offTr.text())
                .contains("offloaded " + huge.length() + " chars")
                .contains("artifact://dump/c9");

        // 4. ToolSearch keeps prompt tool declarations fixed at 2 while discovering & invoking deferred tools.
        AgentTool<Map<String, Object>> stripeRefund = AgentTool.ofMap(
                "stripe_refund",
                "退款处理 Issue a Stripe refund for an invoice",
                Schema.object().required("invoiceId", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("Refunded:" + args.get("invoiceId")));
        AgentTool<Empty> slackPost =
                AgentTool.of("slack_post", "Post to Slack", Empty.class, (in, ctx) -> ToolResult.text("posted"));
        AgentTool<Empty> jiraCreate =
                AgentTool.of("jira_create", "Create Jira issue", Empty.class, (in, ctx) -> ToolResult.text("created"));

        FauxChatModel searchModel = new FauxChatModel()
                .enqueueToolCall("s1", "search_tools", Map.of("query", "退款 stripe"))
                .enqueueToolCall(
                        "s2", "invoke_tool", Map.of("name", "stripe_refund", "arguments", Map.of("invoiceId", "INV-7")))
                .enqueueText("Refund completed.");

        List<String> nestedParents = new ArrayList<>();
        Agent searchAgent = Agent.builder(searchModel)
                .plugin(ToolSearch.of(stripeRefund, slackPost, jiraCreate))
                .interceptor(Interceptors.limitToolConcurrency(1)) // proves nested ctx.callTool does NOT self-deadlock
                .build();
        AgentResponse searchRes = searchAgent.stream("帮我退款 INV-7")
                .onEvent(e -> {
                    if (e instanceof AgentEvent.ToolExecutionStart(var tc, var parent)
                            && "stripe_refund".equals(tc.name())) {
                        nestedParents.add(parent);
                    }
                })
                .complete();

        assertThat(searchRes.text()).isEqualTo("Refund completed.");
        // Prompt tool prefix NEVER changed across all 3 model turns: strictly 2 fixed tools!
        for (ChatModel.Request r : searchModel.requests()) {
            assertThat(r.context().tools())
                    .extracting(ToolDefinition::name)
                    .containsExactly("search_tools", "invoke_tool");
        }
        assertThat(nestedParents).containsExactly("s2");
        assertThat(searchRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult r && r.text().contains("Refunded:INV-7"));
    }

    @Test
    void cacheReadOnlyToolsToolPolicySoftLandingAndEscalateModelHold() {
        // 1. cacheReadOnlyTools caches per session, isolates tenants, and invalidates on write tools.
        AtomicInteger readExecutions = new AtomicInteger();
        AgentTool<Map<String, Object>> getOrder = AgentTool.ofMap(
                        "get_order",
                        "Read order",
                        Schema.object().required("id", Schema.string()).build(),
                        (args, ctx) -> ToolResult.text("v" + readExecutions.incrementAndGet()))
                .readOnly();
        AgentTool<Map<String, Object>> updateOrder = AgentTool.ofMap(
                "update_order",
                "Update order",
                Schema.object().required("id", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("updated"));

        FauxChatModel cacheModel = new FauxChatModel()
                .enqueueToolCall("r1", "get_order", Map.of("id", "42"))
                .enqueueToolCall("r2", "get_order", Map.of("id", "42"))
                .enqueueToolCall("w1", "update_order", Map.of("id", "42"))
                .enqueueToolCall("r3", "get_order", Map.of("id", "42"))
                .enqueueText("session1-done")
                .enqueueToolCall("r4", "get_order", Map.of("id", "42"))
                .enqueueText("session2-done");
        Agent cacheAgent = Agent.builder(cacheModel)
                .tools(getOrder, updateOrder)
                .interceptor(Interceptors.cacheReadOnlyTools(Duration.ofMinutes(1), 32))
                .build();
        try (AgentSession s1 = cacheAgent.newSession("tenant-A");
                AgentSession s2 = cacheAgent.newSession("tenant-B")) {
            AgentResponse r1 = s1.run("check");
            assertThat(r1.text()).isEqualTo("session1-done");
            // r1=miss (v1), r2=hit (v1), w1=invalidates tenant-A, r3=miss (v2)
            assertThat(readExecutions.get()).isEqualTo(2);
            // tenant-B must NOT hit tenant-A's cached entry -> miss (v3)
            assertThat(s2.run("check").text()).isEqualTo("session2-done");
            assertThat(readExecutions.get()).isEqualTo(3);
        }

        // 2. requireBefore rejects out-of-order calls with corrective error, then allows once prerequisite succeeds.
        AtomicInteger refundExecutions = new AtomicInteger();
        AgentTool<Empty> lookupTool =
                AgentTool.of("lookup_order", "Lookup", Empty.class, (in, ctx) -> ToolResult.text("ok"));
        AgentTool<Empty> refundTool = AgentTool.of("refund", "Refund", Empty.class, (in, ctx) -> {
            refundExecutions.incrementAndGet();
            return ToolResult.text("refunded");
        });
        Agent policyAgent = Agent.builder(new FauxChatModel()
                        .enqueueToolCall("p1", "refund", Map.of())
                        .enqueueToolCall("p2", "lookup_order", Map.of())
                        .enqueueToolCall("p3", "refund", Map.of())
                        .enqueueText("policy-ok"))
                .tools(lookupTool, refundTool)
                .interceptor(Interceptors.requireBefore("refund", "lookup_order"))
                .build();
        AgentResponse policyRes = policyAgent.run("refund now");
        assertThat(policyRes.text()).isEqualTo("policy-ok");
        assertThat(refundExecutions.get()).isEqualTo(1);
        assertThat(policyRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr
                        && tr.isError()
                        && tr.text().contains("Prerequisite not satisfied"));

        // 3. softLanding strips tools on the budget turn and injects wrap-up prompt instead of crashing.
        FauxChatModel softModel = new FauxChatModel()
                .enqueueToolCall("s1", "lookup_order", Map.of())
                .enqueueText("Final synthesized summary");
        Agent softAgent = Agent.builder(softModel)
                .tool(lookupTool)
                .maxTurns(2)
                .interceptor(Interceptors.softLanding(2))
                .build();
        AgentResponse softRes = softAgent.run("investigate");
        assertThat(softRes.text()).isEqualTo("Final synthesized summary");
        assertThat(softModel.requests().get(1).context().tools()).isEmpty();
        assertThat(((Message.User)
                                softModel.requests().get(1).context().messages().getLast())
                        .text())
                .contains("Budget limit reached");

        // 4. escalateModel switches from fast model to strong model after consecutive error turns.
        AgentTool<Empty> flaky =
                AgentTool.of("flaky", "Flaky", Empty.class, (in, ctx) -> ToolResult.error("bad syntax"));
        FauxChatModel fastModel =
                new FauxChatModel(ModelInfo.of("test", "fast")).enqueueToolCall("e1", "flaky", Map.of());
        FauxChatModel strongModel =
                new FauxChatModel(ModelInfo.of("test", "strong")).enqueueText("Strong model recovered");
        Agent escalating = Agent.builder(fastModel)
                .tool(flaky)
                .interceptor(Interceptors.escalateModel(strongModel, 1))
                .build();
        AgentResponse escRes = escalating.run("fix it");
        assertThat(escRes.text()).isEqualTo("Strong model recovered");
        assertThat(escRes.finalMessage().model()).isEqualTo("strong");
        assertThat(fastModel.requests()).hasSize(1);
        assertThat(strongModel.requests()).hasSize(1);
    }

    @Test
    void segmentedBarrierConcurrencyLimitDidYouMeanBm25ToolSearchAndVerifyBeforeFinishHold() {
        // 1. Segmented barrier: [read1, read2, seqWrite] runs read1 & read2 in parallel BEFORE seqWrite!
        CountDownLatch bothReadsEntered = new CountDownLatch(2);
        AtomicBoolean readsOverlapped = new AtomicBoolean();
        AtomicInteger maxInFlight = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        AgentTool<Empty> r1 = AgentTool.of("read_one", "R1", Empty.class, (in, ctx) -> {
            int cur = active.incrementAndGet();
            maxInFlight.accumulateAndGet(cur, Math::max);
            bothReadsEntered.countDown();
            try {
                if (bothReadsEntered.await(2, TimeUnit.SECONDS)) readsOverlapped.set(true);
            } finally {
                active.decrementAndGet();
            }
            return ToolResult.text("r1");
        });
        AgentTool<Empty> r2 = AgentTool.of("read_two", "R2", Empty.class, (in, ctx) -> {
            int cur = active.incrementAndGet();
            maxInFlight.accumulateAndGet(cur, Math::max);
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

        Agent segAgent = Agent.builder(new FauxChatModel()
                        .enqueue(new Message.Assistant(
                                List.of(
                                        Content.toolCall("a", "read_one", Map.of()),
                                        Content.toolCall("b", "read_two", Map.of()),
                                        Content.toolCall("c", "apply_edit", Map.of()),
                                        Content.toolCall("d", "read_on", Map.of())),
                                "faux",
                                "faux-model",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null))
                        .enqueueText("verified-draft")
                        .enqueueText("verified-final"))
                .tools(r1, r2, seqWrite)
                .interceptor(Interceptors.limitToolConcurrency(2))
                .interceptor(Interceptors.verifyBeforeFinish(
                        2, out -> out.assistant().text().contains("final") ? null : "Missing 'final' keyword"))
                .build();
        AgentResponse segRes = segAgent.run("run batch");
        assertThat(readsOverlapped.get()).isTrue();
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(2);
        assertThat(segRes.text()).isEqualTo("verified-final");
        assertThat(segRes.turns()).isEqualTo(3); // turn1 tools -> turn2 rejected by verifier -> turn3 accepted
        assertThat(segRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult tr
                        && tr.isError()
                        && tr.text().contains("Did you mean: \"read_one\""));

        // 2. ToolSearch camelCase + CJK bigram + BM25 IDF + pluggable Retriever
        AgentTool<Empty> tProfile =
                AgentTool.of("getUserProfile", "获取用户资料", Empty.class, (in, ctx) -> ToolResult.text("p"));
        AgentTool<Empty> tOrder =
                AgentTool.of("queryOrderStatus", "查询用户订单状态", Empty.class, (in, ctx) -> ToolResult.text("o"));
        AgentTool<Empty> tRefund =
                AgentTool.of("stripeRefund", "处理退款与账单冲正", Empty.class, (in, ctx) -> ToolResult.text("r"));
        ToolSearch ts = ToolSearch.of(tProfile, tOrder, tRefund);
        assertThat(ts.search("profile", 3)).extracting(AgentTool::name).containsExactly("getUserProfile");
        assertThat(ts.search("订单查询", 3)).extracting(AgentTool::name).startsWith("queryOrderStatus");
        assertThat(ts.search("退款", 3)).extracting(AgentTool::name).containsExactly("stripeRefund");

        ToolSearch customTs = ToolSearch.builder()
                .tools(tProfile, tOrder, tRefund)
                .retriever((q, cat, lim) -> List.of(tRefund))
                .build();
        assertThat(customTs.search("anything", 2)).extracting(AgentTool::name).containsExactly("stripeRefund");
    }
}
