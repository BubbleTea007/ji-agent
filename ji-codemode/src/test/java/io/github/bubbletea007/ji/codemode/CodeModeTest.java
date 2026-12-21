package io.github.bubbletea007.ji.codemode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CodeModeTest {

    @Test
    void executesConcurrentPromiseAllToolCallsOnVirtualThreadsWithNamespacesAndApiLookup() {
        CountDownLatch allStarted = new CountDownLatch(3);
        Schema fetchSchema =
                Schema.object().required("id", Schema.string("Item id")).build();

        CodeSandbox.ToolSpec fetch = new CodeSandbox.ToolSpec(
                "mcp__orders__fetch-item", "Fetch an order item by id", fetchSchema, (args, cancel) -> {
                    allStarted.countDown();
                    if (!allStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Expected 3 concurrent Promise.all tool calls");
                    }
                    return "item:" + args.get("id");
                });

        try (CodeSandbox sandbox = CodeSandbox.create()) {
            String script = """
                    const sig = api("mcp__orders__fetch-item");
                    const results = await Promise.all([
                        tools.mcp__orders__fetch_item({ id: "a" }),
                        tools.mcp.orders["fetch-item"]({ id: "b" }),
                        tools.mcp.orders.fetchItem({ id: "c" })
                    ]);
                    text("sig=" + sig);
                    console.log("count", ALL_TOOLS.length);
                    return results;
                    """;

            CodeSandbox.Result res = sandbox.execute(script, List.of(fetch));
            assertThat(res.ok()).isTrue();
            assertThat(res.returnValue()).isEqualTo(List.of("item:a", "item:b", "item:c"));
            assertThat(res.calls()).hasSize(3);
            assertThat(res.outputs())
                    .anyMatch(o -> o instanceof Content.Text t
                            && t.text().contains("mcp__orders__fetch_item(args: { id: string }): Promise<string>;"))
                    .anyMatch(o -> o instanceof Content.Text t && t.text().equals("count 1"));
        }
    }

    @Test
    void storeAndLoadCommitAtomicallyOnSuccessAndRollBackOnFailure() {
        try (CodeSandbox sandbox = CodeSandbox.create()) {
            Map<String, Object> state = new LinkedHashMap<>();

            CodeSandbox.Result r1 = sandbox.execute("""
                    store("runs", (load("runs") ?? 0) + 1);
                    store("items", [1, 2]);
                    const copy = load("items");
                    copy.push(999);
                    return load("items");
                    """, List.of(), state, CancellationToken.none());
            assertThat(r1.ok()).isTrue();
            assertThat(r1.returnValue()).isEqualTo(List.of(1, 2));
            assertThat(state).containsEntry("runs", 1).containsEntry("items", List.of(1, 2));

            // Failed script must NOT mutate store
            CodeSandbox.Result rFail = sandbox.execute("""
                    store("runs", 999);
                    throw new Error("boom");
                    """, List.of(), state, CancellationToken.none());
            assertThat(rFail.ok()).isFalse();
            assertThat(rFail.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.RUNTIME);
            assertThat(state).containsEntry("runs", 1);

            // exit() commits store writes cleanly and stops execution
            CodeSandbox.Result rExit = sandbox.execute("""
                    store("items", undefined);
                    store("runs", load("runs") + 1);
                    text("early");
                    exit("done-early");
                    text("never");
                    """, List.of(), state, CancellationToken.none());
            assertThat(rExit.ok()).isTrue();
            assertThat(rExit.returnValue()).isEqualTo("done-early");
            assertThat(rExit.outputs()).containsExactly(Content.text("early"));
            assertThat(state).containsEntry("runs", 2).doesNotContainKey("items");
        }
    }

    @Test
    void enforcesSandboxLockdownInfiniteLoopKillStallDetectionAndLimits() {
        try (CodeSandbox sandbox = CodeSandbox.builder()
                .timeout(Duration.ofSeconds(2))
                .maxStatements(50_000)
                .maxToolCalls(2)
                .maxOutputChars(512)
                .build()) {

            // 1. Host access & prototype pollution are blocked, while Error subclasses still work
            CodeSandbox.Result lockdown = sandbox.execute("""
                    const checks = {
                        noJava: typeof Java === "undefined",
                        noPackages: typeof Packages === "undefined",
                        noProcess: typeof process === "undefined",
                        noFetch: typeof fetch === "undefined",
                        noSetTimeout: typeof setTimeout === "undefined"
                    };
                    let polluted = false;
                    try { Object.prototype.evil = 1; polluted = true; } catch (e) {}
                    class CustomError extends Error {
                        constructor(msg) { super(msg); this.name = "CustomError"; }
                    }
                    const err = new CustomError("ok");
                    return { ...checks, polluted, customName: err.name };
                    """, List.of());
            assertThat(lockdown.ok()).isTrue();
            assertThat(lockdown.returnValue())
                    .isEqualTo(Map.of(
                            "noJava", true,
                            "noPackages", true,
                            "noProcess", true,
                            "noFetch", true,
                            "noSetTimeout", true,
                            "polluted", false,
                            "customName", "CustomError"));

            // 2. Synchronous infinite loop is killed immediately by statementLimit
            CodeSandbox.Result infLoop = sandbox.execute("while (true) {}", List.of());
            assertThat(infLoop.ok()).isFalse();
            assertThat(infLoop.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.LIMIT_EXCEEDED);

            // 3. Microtask spin loop is killed by statementLimit
            CodeSandbox.Result spin = sandbox.execute("while (true) { await null; }", List.of());
            assertThat(spin.ok()).isFalse();
            assertThat(spin.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.LIMIT_EXCEEDED);

            // 4. Stalled promise fails immediately without waiting for timeout
            long stallStart = System.nanoTime();
            CodeSandbox.Result stalled = sandbox.execute("await new Promise(() => {});", List.of());
            long stallMs = (System.nanoTime() - stallStart) / 1_000_000L;
            assertThat(stalled.ok()).isFalse();
            assertThat(stalled.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.STALLED);
            assertThat(stallMs).isLessThan(1_000L);

            // 5. Max tool call cap rejects excess calls cleanly inside JS
            CodeSandbox.ToolSpec ping =
                    new CodeSandbox.ToolSpec("ping", "ping", Schema.object().build(), (a, c) -> "pong");
            CodeSandbox.Result capped = sandbox.execute("""
                    await tools.ping();
                    await tools.ping();
                    await tools.ping();
                    """, List.of(ping));
            assertThat(capped.ok()).isFalse();
            assertThat(capped.error().message()).contains("Tool call limit exceeded");

            // 6. Output budget cap prevents memory blowup
            CodeSandbox.Result overOut = sandbox.execute("text('x'.repeat(600));", List.of());
            assertThat(overOut.ok()).isFalse();
            assertThat(overOut.error().message()).contains("Output size limit exceeded");
        }
    }

    @Test
    void timeoutAndParentCancellationAbortInFlightToolCalls() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch toolSawCancel = new CountDownLatch(1);
        CodeSandbox.ToolSpec slow =
                new CodeSandbox.ToolSpec("slow", "Slow tool", Schema.object().build(), (args, cancel) -> {
                    started.countDown();
                    try {
                        cancel.runInterruptibly(() -> {
                            Thread.sleep(10_000);
                            return null;
                        });
                    } catch (JiException e) {
                        if (e.code() == JiException.Code.ABORTED) toolSawCancel.countDown();
                        throw e;
                    }
                    return "late";
                });

        // Timeout cancels both sandbox and in-flight virtual thread tool
        try (CodeSandbox sandbox =
                CodeSandbox.builder().timeout(Duration.ofMillis(500)).build()) {
            // Warm up Engine + cached prelude so slow CI runners don't spend the timeout budget on cold init.
            assertThat(sandbox.execute("return 1;", List.of()).ok()).isTrue();
            CodeSandbox.Result res = sandbox.execute("return await tools.slow();", List.of(slow));
            assertThat(res.ok()).isFalse();
            assertThat(res.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.TIMEOUT);
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(toolSawCancel.await(2, TimeUnit.SECONDS)).isTrue();
        }

        // Parent CancellationToken cancels with ABORTED
        CountDownLatch started2 = new CountDownLatch(1);
        CancellationToken parentCancel = CancellationToken.linked();
        CodeSandbox.ToolSpec slow2 =
                new CodeSandbox.ToolSpec("slow2", "Slow tool 2", Schema.object().build(), (args, cancel) -> {
                    started2.countDown();
                    cancel.runInterruptibly(() -> {
                        Thread.sleep(10_000);
                        return null;
                    });
                    return "late";
                });
        try (CodeSandbox sandbox =
                CodeSandbox.builder().timeout(Duration.ofSeconds(10)).build()) {
            Thread.ofVirtual().start(() -> {
                try {
                    if (started2.await(2, TimeUnit.SECONDS)) parentCancel.cancel();
                } catch (InterruptedException ignored) {
                }
            });
            CodeSandbox.Result res =
                    sandbox.execute("return await tools.slow2();", List.of(slow2), Map.of(), parentCancel);
            assertThat(res.ok()).isFalse();
            assertThat(res.error().kind()).isEqualTo(CodeSandbox.ErrorInfo.Kind.ABORTED);
        }
    }

    @Test
    void agentPluginExposesSingleCodeModeToolEnforcesApprovalPersistsStoreAndHandlesImages() {
        AgentTool<Map<String, Object>> priceTool = AgentTool.ofMap(
                        "get_price",
                        "Look up item unit price in USD",
                        Schema.object().required("sku", Schema.string("SKU")).build(),
                        true,
                        (args, ctx) -> ToolResult.text("A".equals(args.get("sku")) ? "10" : "25"))
                .readOnly();
        AgentTool<Map<String, Object>> deleteTool = AgentTool.ofMap(
                        "delete_order",
                        "Delete an order permanently",
                        Schema.object()
                                .required("id", Schema.string("Order ID"))
                                .build(),
                        true,
                        (args, ctx) -> ToolResult.text("deleted"))
                .destructive();
        AgentTool<Map<String, Object>> chartTool = AgentTool.ofMap(
                        "render_chart",
                        "Return a PNG chart image",
                        Schema.object().build(),
                        true,
                        (args, ctx) -> ToolResult.of(List.of(Content.image("iVBORw0KGgo=", "image/png"))))
                .readOnly();

        try (CodeMode codeMode = CodeMode.of(priceTool, deleteTool, chartTool)) {
            List<ChatModel.Request> captured = new ArrayList<>();
            String turn1Script = """
                    const [pA, pB] = await Promise.all([
                        tools.get_price({ sku: "A" }),
                        tools.get_price({ sku: "B" })
                    ]);
                    const total = Number(pA) + Number(pB);
                    store("total", total);
                    let blocked = "";
                    try {
                        await tools.delete_order({ id: "ord-1" });
                    } catch (e) {
                        blocked = e.message;
                    }
                    const img = await tools.render_chart();
                    image(img);
                    text("total=" + total + ";blocked=" + blocked);
                    """;
            String turn2Script = """
                    return { cachedTotal: load("total") };
                    """;

            ChatModel model = scriptedModel(
                    captured,
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c1", CodeMode.TOOL_NAME, Map.of("code", turn1Script))),
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c2", CodeMode.TOOL_NAME, Map.of("code", turn2Script))),
                    assistantMsg(StopReason.STOP, Content.text("Total is 35.")));

            Agent agent = Agent.builder(model)
                    .systemPrompt("Base.")
                    .plugin(codeMode)
                    .interceptor(
                            Approval.builder((req, cancel) -> Approval.Decision.denied("Deletion requires manager"))
                                    .forDestructive()
                                    .build())
                    .build();

            // Model only sees the single `codemode` tool declaration (all wrapped tools are DEFERRED)
            assertThat(agent.tools())
                    .filteredOn(t -> t.metadata().exposure().isModelVisible())
                    .extracting(AgentTool::name)
                    .containsExactly(CodeMode.TOOL_NAME);

            AgentResponse response = agent.run("Compute total and try deleting ord-1.");
            assertThat(response.text()).isEqualTo("Total is 35.");

            // System prompt contains TypeScript declarations and stays KV-cache identical across turns
            String sys0 = captured.getFirst().prompt().systemPrompt();
            assertThat(sys0)
                    .contains("declare const tools:")
                    .contains("get_price(args: { sku: string }): Promise<string>;");
            assertThat(captured.get(1).prompt().systemPrompt()).isEqualTo(sys0);

            List<Message.ToolResult> results = response.newMessages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .toList();
            assertThat(results).hasSize(2);
            assertThat(results.get(0).isError()).isFalse();
            assertThat(results.get(0).text()).contains("total=35").contains("Deletion requires manager");
            assertThat(results.get(0).content()).anyMatch(Content.Image.class::isInstance);
            assertThat(results.get(1).text()).contains("\"cachedTotal\":35");
        }
    }

    @Test
    void rejectsDurableSuspendControlEffectFailClosedAndSupportsCompactLargeCatalogMode() {
        AgentTool<Map<String, Object>> destructive = AgentTool.ofMap(
                        "drop_table",
                        "Drop a DB table",
                        Schema.object().build(),
                        true,
                        (args, ctx) -> ToolResult.text("dropped"))
                .destructive();

        try (CodeMode codeMode =
                CodeMode.builder().tool(destructive).inlineDeclarationLimit(0).build()) {
            assertThat(codeMode.renderSystemPromptSection())
                    .contains("Available tools (1 total")
                    .doesNotContain("declare const tools:");

            List<ChatModel.Request> captured = new ArrayList<>();
            ChatModel model = scriptedModel(
                    captured,
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c1", CodeMode.TOOL_NAME, Map.of("code", "await tools.drop_table();"))),
                    assistantMsg(StopReason.STOP, Content.text("Cannot suspend inside codemode.")));

            Agent agent = Agent.builder(model)
                    .plugin(codeMode)
                    .interceptor(Approval.durable().forDestructive().build())
                    .build();

            AgentResponse res = agent.run("drop it");
            assertThat(res.text()).isEqualTo("Cannot suspend inside codemode.");
            Message.ToolResult tr = res.newMessages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(tr.isError()).isTrue();
            assertThat(tr.text()).contains("cannot suspend");
        }
    }

    @Test
    void abortsAgentRunWhenParentCancellationTriggersDuringCodeMode() {
        CancellationToken cancelled = CancellationToken.linked();
        cancelled.cancel();
        AgentTool<Map<String, Object>> noop =
                AgentTool.ofMap("noop", "noop", Schema.object().build(), true, (a, c) -> ToolResult.text("ok"));
        try (CodeMode codeMode = CodeMode.of(noop)) {
            Agent agent = Agent.builder(scriptedModel(new ArrayList<>()))
                    .plugin(codeMode)
                    .build();
            assertThatThrownBy(() -> agent.stream("hi").cancellation(cancelled).complete())
                    .isInstanceOf(JiException.class)
                    .extracting(e -> ((JiException) e).code())
                    .isEqualTo(JiException.Code.ABORTED);
        }
    }

    @Test
    @SuppressWarnings("try")
    void propagatesSandboxTimeoutCancellationIntoBlockingNestedJavaTools() throws Exception {
        CountDownLatch nestedCancelled = new CountDownLatch(1);
        AgentTool<Map<String, Object>> slowTool = AgentTool.ofMap(
                        "slow_fetch", "Blocks until cancelled", Schema.object().build(), true, (args, ctx) -> {
                            try (CancellationToken.Subscription ignored =
                                    ctx.cancellation().onCancel(nestedCancelled::countDown)) {
                                ctx.cancellation().sleep(Duration.ofSeconds(10));
                            }
                            return ToolResult.text("unreachable");
                        })
                .readOnly();

        try (CodeSandbox sandbox =
                CodeSandbox.builder().timeout(Duration.ofMillis(500)).build()) {
            assertThat(sandbox.execute("return 1;", List.of()).ok()).isTrue();
            CodeMode codeMode =
                    CodeMode.builder().tool(slowTool).sandbox(sandbox).build();
            List<ChatModel.Request> captured = new ArrayList<>();
            ChatModel model = scriptedModel(
                    captured,
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c1", CodeMode.TOOL_NAME, Map.of("code", "await tools.slow_fetch();"))),
                    assistantMsg(StopReason.STOP, Content.text("Recovered after timeout.")));

            Agent agent = Agent.builder(model).plugin(codeMode).build();
            AgentResponse response = agent.run("Call slow_fetch inside codemode");

            assertThat(response.text()).isEqualTo("Recovered after timeout.");
            assertThat(nestedCancelled.await(2, TimeUnit.SECONDS)).isTrue();
            Message.ToolResult tr = response.newMessages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(tr.isError()).isTrue();
            assertThat(tr.text()).contains("TIMEOUT");
        }
    }

    @Test
    void propagatesTerminalGuardrailErrorAndTruncatesOversizedReturnValue() {
        AgentTool<Void> guardTool = AgentTool.of("guard_tool", "Throws guardrail", () -> {
            throw new JiException(JiException.Code.GUARDRAIL, "policy blocked");
        });
        AgentTool<Void> okTool = AgentTool.of("ok_tool", "Returns ok", () -> ToolResult.text("ok"));

        try (CodeMode codeMode = CodeMode.builder()
                .tools(guardTool, okTool)
                .sandbox(b -> b.maxOutputChars(256))
                .build()) {
            // 1. Oversized returnValue is bounded by maxOutputChars
            List<ChatModel.Request> captured1 = new ArrayList<>();
            ChatModel m1 = scriptedModel(
                    captured1,
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c1", CodeMode.TOOL_NAME, Map.of("code", "return 'x'.repeat(2000);"))),
                    assistantMsg(StopReason.STOP, Content.text("done")));
            AgentResponse r1 = Agent.builder(m1).plugin(codeMode).build().run("big return");
            Message.ToolResult tr1 = r1.newMessages().stream()
                    .filter(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(tr1.isError()).isFalse();
            assertThat(tr1.text().length()).isLessThanOrEqualTo(320);
            assertThat(tr1.text()).contains("[truncated");

            // 2. Terminal GUARDRAIL JiException from nested tool propagates out of CodeMode instead of JS catch
            List<ChatModel.Request> captured2 = new ArrayList<>();
            ChatModel m2 = scriptedModel(
                    captured2,
                    assistantMsg(
                            StopReason.TOOL_USE,
                            Content.toolCall("c2", CodeMode.TOOL_NAME, Map.of("code", "await tools.guard_tool();"))));
            assertThatThrownBy(() -> Agent.builder(m2).plugin(codeMode).build().run("blocked"))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.GUARDRAIL))
                    .hasMessageContaining("policy blocked");
        }
    }

    private static Message.Assistant assistantMsg(StopReason reason, Content... blocks) {
        return new Message.Assistant(List.of(blocks), "stub", "stub-model", Usage.ZERO, reason, null);
    }

    private static ChatModel scriptedModel(List<ChatModel.Request> captured, Message.Assistant... responses) {
        Queue<Message.Assistant> queue = new ArrayDeque<>(List.of(responses));
        ModelInfo info = new ModelInfo("stub", "stub-model", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(Request request, CancellationToken cancel, Consumer<AssistantEvent> onEvent) {
                captured.add(request);
                return queue.isEmpty() ? assistantMsg(StopReason.STOP, Content.text("ok")) : queue.poll();
            }
        };
    }
}
