package io.github.bubbletea007.ji.core;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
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
                .interceptor(AgentInterceptor.truncateToolOutput(120))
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
                .interceptor(AgentInterceptor.loopGuard(2))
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
}
