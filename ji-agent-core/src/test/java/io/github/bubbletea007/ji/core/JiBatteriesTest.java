package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import io.github.bubbletea007.ji.ai.ToolDefinition;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.middleware.Interceptors;
import io.github.bubbletea007.ji.middleware.ToolSearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiBatteriesTest {

    record Empty() {}

    @Test
    void truncateLoopGuardDynamicContextParallelGuardOffloadAndToolSearchWorkEndToEnd() {
        // 1. truncateToolOutput trims giant text while preserving image blocks.
        String giant = "H".repeat(200) + "M".repeat(200) + "T".repeat(200);
        AgentTool<Empty> bigTool = AgentTool.of(
                "big",
                "Big",
                Empty.class,
                (in, ctx) -> new ToolResult(
                        List.of(Content.text(giant), Content.image("aW1n", "image/png")),
                        false,
                        new ToolResult.Effect.None(),
                        null,
                        null));
        Agent truncAgent = Agent.builder(
                        new ScriptedModel().toolCall("c1", "big", Map.of()).text("done"))
                .tool(bigTool)
                .interceptor(Interceptors.truncateToolOutput(120))
                .build();
        Message.ToolResult tr = truncAgent.run("go").newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(tr.text()).contains("[truncated ").hasSizeLessThanOrEqualTo(120);
        assertThat(tr.content()).anyMatch(Content.Image.class::isInstance);

        // 2. loopGuard allows up to maxRepeats identical calls, then short-circuits; resets cleanly per run.
        AtomicInteger calls = new AtomicInteger();
        AgentTool<Empty> ping =
                AgentTool.of("ping", "Ping", Empty.class, (in, ctx) -> ToolResult.text("p" + calls.incrementAndGet()));
        Agent guarded = Agent.builder(new ScriptedModel()
                        .toolCall("c1", "ping", Map.of())
                        .toolCall("c2", "ping", Map.of())
                        .toolCall("c3", "ping", Map.of())
                        .text("stopped"))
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

        // 3. dynamicContext appends ephemeral tail without mutating systemPrompt or persisting to session history.
        ScriptedModel dynModel = new ScriptedModel().text("ok1").text("ok2");
        Agent dynAgent = Agent.builder(dynModel)
                .systemPrompt("Static system")
                .interceptor(Interceptors.dynamicContext(call -> "Now=T" + call.turn()))
                .build();
        try (AgentSession session = dynAgent.newSession("dyn-1")) {
            session.run("hello");
            assertThat(dynModel.requests.getFirst().prompt().systemPrompt()).isEqualTo("Static system");
            assertThat(dynModel.requests.getFirst().prompt().messages())
                    .extracting(m -> ((Message.User) m).text())
                    .containsExactly("hello", "Now=T1");
            assertThat(session.messages()).hasSize(2);
        }

        // 4. parallelGuard blocks mutating tools before verdict and trips with GUARDRAIL.
        AtomicBoolean writeExecuted = new AtomicBoolean();
        CountDownLatch guardLatch = new CountDownLatch(1);
        AgentTool<Empty> mutating = AgentTool.of("delete_db", "Delete DB", Empty.class, (in, ctx) -> {
            writeExecuted.set(true);
            return ToolResult.text("deleted");
        });
        Agent guardedAgent = Agent.builder(new ScriptedModel()
                        .toolCall("c1", "delete_db", Map.of())
                        .text("never"))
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

        // 5. offloadToolOutput persists oversized output via OutputOffloader and preserves locator pointer.
        String huge = "START-" + "X".repeat(400) + "-END";
        Map<String, String> artifactStore = new ConcurrentHashMap<>();
        Agent offloadAgent = Agent.builder(
                        new ScriptedModel().toolCall("c9", "dump", Map.of()).text("ok"))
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

        // 6. ToolSearch keeps prompt tool declarations fixed at 2 while discovering & invoking deferred tools.
        AgentTool<Map<String, Object>> stripeRefund = AgentTool.ofMap(
                "stripe_refund",
                "退款处理 Issue a Stripe refund for an invoice",
                Schema.object().required("invoiceId", Schema.string()).build(),
                (args, ctx) -> ToolResult.text("Refunded:" + args.get("invoiceId")));
        AgentTool<Empty> slackPost =
                AgentTool.of("slack_post", "Post to Slack", Empty.class, (in, ctx) -> ToolResult.text("posted"));
        AgentTool<Empty> jiraCreate =
                AgentTool.of("jira_create", "Create Jira issue", Empty.class, (in, ctx) -> ToolResult.text("created"));

        ScriptedModel searchModel = new ScriptedModel()
                .toolCall("s1", "search_tools", Map.of("query", "退款 stripe"))
                .toolCall(
                        "s2", "invoke_tool", Map.of("name", "stripe_refund", "arguments", Map.of("invoiceId", "INV-7")))
                .text("Refund completed.");

        List<String> nestedParents = new ArrayList<>();
        Agent searchAgent = Agent.builder(searchModel)
                .plugin(ToolSearch.of(stripeRefund, slackPost, jiraCreate))
                .interceptor(Interceptors.limitToolConcurrency(1))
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
        for (ChatModel.Request r : searchModel.requests) {
            assertThat(r.prompt().tools())
                    .extracting(ToolDefinition::name)
                    .containsExactly("search_tools", "invoke_tool");
        }
        assertThat(nestedParents).containsExactly("s2");
        assertThat(searchRes.newMessages())
                .anyMatch(m -> m instanceof Message.ToolResult r && r.text().contains("Refunded:INV-7"));

        // 7. ToolSearch camelCase + CJK bigram + BM25 IDF + pluggable Retriever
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

    @Test
    void cacheReadOnlyToolPolicySoftLandingEscalateModelAndVerifyBeforeFinishHold() {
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

        Agent cacheAgent = Agent.builder(new ScriptedModel()
                        .toolCall("r1", "get_order", Map.of("id", "42"))
                        .toolCall("r2", "get_order", Map.of("id", "42"))
                        .toolCall("w1", "update_order", Map.of("id", "42"))
                        .toolCall("r3", "get_order", Map.of("id", "42"))
                        .text("session1-done")
                        .toolCall("r4", "get_order", Map.of("id", "42"))
                        .text("session2-done"))
                .tools(getOrder, updateOrder)
                .interceptor(Interceptors.cacheReadOnlyTools(Duration.ofMinutes(1), 32))
                .build();
        try (AgentSession s1 = cacheAgent.newSession("tenant-A");
                AgentSession s2 = cacheAgent.newSession("tenant-B")) {
            assertThat(s1.run("check").text()).isEqualTo("session1-done");
            assertThat(readExecutions.get()).isEqualTo(2);
            assertThat(s2.run("check").text()).isEqualTo("session2-done");
            assertThat(readExecutions.get()).isEqualTo(3);
        }

        // 2. requireBefore rejects out-of-order calls, then allows once prerequisite succeeds.
        AtomicInteger refundExecutions = new AtomicInteger();
        AgentTool<Empty> lookupTool =
                AgentTool.of("lookup_order", "Lookup", Empty.class, (in, ctx) -> ToolResult.text("ok"));
        AgentTool<Empty> refundTool = AgentTool.of("refund", "Refund", Empty.class, (in, ctx) -> {
            refundExecutions.incrementAndGet();
            return ToolResult.text("refunded");
        });
        Agent policyAgent = Agent.builder(new ScriptedModel()
                        .toolCall("p1", "refund", Map.of())
                        .toolCall("p2", "lookup_order", Map.of())
                        .toolCall("p3", "refund", Map.of())
                        .text("policy-ok"))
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

        // 3. softLanding strips tools on budget turn and injects wrap-up prompt.
        ScriptedModel softModel =
                new ScriptedModel().toolCall("s1", "lookup_order", Map.of()).text("Final summary");
        Agent softAgent = Agent.builder(softModel)
                .tool(lookupTool)
                .maxTurns(2)
                .interceptor(Interceptors.softLanding(2))
                .build();
        assertThat(softAgent.run("investigate").text()).isEqualTo("Final summary");
        assertThat(softModel.requests.get(1).prompt().tools()).isEmpty();
        assertThat(((Message.User) softModel.requests.get(1).prompt().messages().getLast()).text())
                .contains("Budget limit reached");

        // 4. escalateModel escalates after N consecutive error turns and resets counter on clean non-tool turns.
        AgentTool<Empty> flaky = AgentTool.of("flaky", "Flaky", Empty.class, (in, ctx) -> ToolResult.error("bad"));
        ScriptedModel fastModel = new ScriptedModel(ModelInfo.of("test", "fast")).toolCall("e1", "flaky", Map.of());
        ScriptedModel strongModel = new ScriptedModel(ModelInfo.of("test", "strong")).text("Strong recovered");
        Agent escalating = Agent.builder(fastModel)
                .tool(flaky)
                .interceptor(Interceptors.escalateModel(strongModel, 1))
                .build();
        AgentResponse escRes = escalating.run("fix it");
        assertThat(escRes.text()).isEqualTo("Strong recovered");
        assertThat(escRes.finalMessage().model()).isEqualTo("strong");

        // Clean non-tool turn resets consecutive error counter (verifyBeforeFinish + escalateModel(2)).
        ScriptedModel fastNoEsc = new ScriptedModel(ModelInfo.of("test", "fast"))
                .toolCall("e1", "flaky", Map.of())
                .text("draft")
                .toolCall("e2", "flaky", Map.of())
                .text("verified-final");
        ScriptedModel unusedStrong = new ScriptedModel(ModelInfo.of("test", "strong")).text("should-not-run");
        Agent nonEsc = Agent.builder(fastNoEsc)
                .tool(flaky)
                .interceptor(Interceptors.escalateModel(unusedStrong, 2))
                .interceptor(Interceptors.verifyBeforeFinish(
                        2, out -> out.assistant().text().contains("final") ? null : "Must include 'final'"))
                .build();
        AgentResponse nonEscRes = nonEsc.run("go");
        assertThat(nonEscRes.text()).isEqualTo("verified-final");
        assertThat(unusedStrong.requests).isEmpty();
    }

    static class DescriptionAliasService {
        @Tool(description = "Explicit description alias")
        public String ping() {
            return "pong";
        }
    }

    @Test
    void parallelGuardNeverLeaksThreadInterruptFlagAndToolDescriptionAliasWorks() {
        List<AgentTool<?>> aliasTools = AgentTools.from(new DescriptionAliasService());
        assertThat(aliasTools).singleElement().satisfies(t -> {
            assertThat(t.name()).isEqualTo("ping");
            assertThat(t.description()).isEqualTo("Explicit description alias");
        });

        // Stress test: parallelGuard tripping repeatedly must never leave the caller thread interrupted.
        AgentTool<Empty> mutating = AgentTool.of("mutate", "Mutate", Empty.class, (in, ctx) -> ToolResult.text("ok"));
        AgentTool<Empty> quick = AgentTool.of("quick", "Quick", Empty.class, (in, ctx) -> ToolResult.text("ok"));
        for (int i = 0; i < 25; i++) {
            Agent guardAgent = Agent.builder(new ScriptedModel().toolCall("c1", "mutate", Map.of()))
                    .tool(mutating)
                    .interceptor(Interceptors.parallelGuard(call -> "Blocked #" + call.sessionId()))
                    .build();
            assertThatThrownBy(() -> guardAgent.run("bad"))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.GUARDRAIL));
            assertThat(Thread.currentThread().isInterrupted()).isFalse();

            Agent limiterAgent = Agent.builder(new ScriptedModel()
                            .toolCall("q1", "quick", Map.of())
                            .text("ok"))
                    .tool(quick)
                    .interceptor(Interceptors.limitToolConcurrency(1))
                    .build();
            assertThat(limiterAgent.run("ok").text()).isEqualTo("ok");
        }
    }

    private static final class ScriptedModel implements ChatModel {
        private final ModelInfo info;
        private final Queue<Message.Assistant> replies = new ArrayDeque<>();
        final List<Request> requests = new ArrayList<>();

        ScriptedModel() {
            this(ModelInfo.of("test", "scripted"));
        }

        ScriptedModel(ModelInfo info) {
            this.info = info;
        }

        ScriptedModel text(String text) {
            replies.add(new Message.Assistant(
                    List.of(Content.text(text)), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null));
            return this;
        }

        ScriptedModel toolCall(String id, String name, Map<String, Object> args) {
            replies.add(new Message.Assistant(
                    List.of(Content.toolCall(id, name, args)),
                    info.provider(),
                    info.id(),
                    Usage.ZERO,
                    StopReason.TOOL_USE,
                    null));
            return this;
        }

        @Override
        public ModelInfo info() {
            return info;
        }

        @Override
        public Message.Assistant chat(
                Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
            requests.add(request);
            return replies.isEmpty()
                    ? new Message.Assistant(
                            List.of(Content.text("")), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null)
                    : replies.remove();
        }
    }
}
