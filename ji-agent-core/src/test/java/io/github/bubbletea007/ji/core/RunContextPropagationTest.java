package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.middleware.Subagents;

import static org.assertj.core.api.Assertions.assertThat;

class RunContextPropagationTest {

    private static final RunContext.Key<String> TENANT_ID = RunContext.Key.of("tenantId");
    private static final RunContext.Key<String> USER_ID = RunContext.Key.of("userId");
    private static final RunContext.Key<String> LOCAL_SECRET = RunContext.Key.local("localOnly");

    static final class OrderTools {
        @Tool(value = "List orders for the authenticated caller", readOnly = true)
        public String listOrders(RunContext ctx) {
            return ctx.get(TENANT_ID) + ":" + ctx.get(USER_ID) + ":" + ctx.get(LOCAL_SECRET);
        }
    }

    @Test
    void agentStreamContextSeedsRunAndInjectsDirectlyIntoAnnotatedToolsOnVirtualThreads() {
        List<String> observed = new CopyOnWriteArrayList<>();
        FauxChatModel model = new FauxChatModel()
                .enqueue(new Message.Assistant(
                        List.of(
                                Content.toolCall("c1", "listOrders", Map.of()),
                                Content.toolCall("c2", "check_ctx", Map.of())),
                        "faux",
                        "faux-model",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");

        AgentTool<Map<String, Object>> lambdaTool = AgentTool.ofMap(
                        "check_ctx", "Check context", Schema.object().build(), (args, ctx) -> {
                            observed.add(ctx.runContext().get(TENANT_ID) + "/"
                                    + ctx.runContext().get(USER_ID));
                            return ToolResult.text("ok");
                        })
                .readOnly();

        Agent agent = Agent.builder(model)
                .toolsFrom(new OrderTools())
                .tool(lambdaTool)
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .interceptor(AgentInterceptor.beforeModel(call -> {
                    observed.add("model:" + call.context().get(TENANT_ID));
                    return call;
                }))
                .build();

        AgentResponse res = agent.stream("check")
                .context(TENANT_ID, "acme")
                .context(USER_ID, "u-42")
                .context(LOCAL_SECRET, "parent-only")
                .complete();

        assertThat(res.text()).isEqualTo("done");
        assertThat(observed).contains("model:acme", "acme/u-42");
        Message.ToolResult ordersResult = res.newMessages().stream()
                .filter(Message.ToolResult.class::isInstance)
                .map(Message.ToolResult.class::cast)
                .filter(tr -> "listOrders".equals(tr.toolName()))
                .findFirst()
                .orElseThrow();
        assertThat(ordersResult.text()).isEqualTo("acme:u-42:parent-only");
    }

    @Test
    void agentAsToolInheritsUserKeysIsolatesLocalKeysAndDoesNotMutateParent() {
        AtomicReference<String> childSawTenant = new AtomicReference<>();
        AtomicReference<String> childSawLocal = new AtomicReference<>("unset");
        AtomicReference<String> parentAfterChild = new AtomicReference<>();

        FauxChatModel childModel = new FauxChatModel()
                .enqueueToolCall("child-1", "child_tool", Map.of())
                .enqueueText("child-done");
        Agent child = Agent.builder(childModel)
                .tool(AgentTool.ofMap(
                        "child_tool", "Child tool", Schema.object().build(), (args, ctx) -> {
                            childSawTenant.set(ctx.runContext().get(TENANT_ID));
                            childSawLocal.set(ctx.runContext().get(LOCAL_SECRET));
                            ctx.runContext().set(TENANT_ID, "mutated-in-child");
                            return ToolResult.text("child-ok");
                        }))
                .build();

        FauxChatModel parentModel = new FauxChatModel()
                .enqueueToolCall("p1", "delegate", Map.of("task", "run"))
                .enqueueText("parent-done");
        Agent parent = Agent.builder(parentModel)
                .tool(child.asTool("delegate", "Delegate to child"))
                .interceptor(AgentInterceptor.afterTurn((call, outcome) -> {
                    parentAfterChild.set(call.context().get(TENANT_ID));
                    return outcome;
                }))
                .build();

        AgentResponse res = parent.stream("go")
                .context(TENANT_ID, "acme")
                .context(LOCAL_SECRET, "do-not-leak")
                .complete();

        assertThat(res.text()).isEqualTo("parent-done");
        assertThat(childSawTenant.get()).isEqualTo("acme");
        assertThat(childSawLocal.get()).isNull();
        assertThat(parentAfterChild.get()).isEqualTo("acme");
    }

    @Test
    void subagentsInheritUserContextOnSpawnAndContinuationWhileIsolatingLocalKeys() {
        List<String> childObservations = new CopyOnWriteArrayList<>();

        FauxChatModel workerModel = new FauxChatModel()
                .enqueueToolCall("w1", "probe", Map.of())
                .enqueueText("turn1-ok")
                .enqueueToolCall("w2", "probe", Map.of())
                .enqueueText("turn2-ok");
        Agent worker = Agent.builder(workerModel)
                .tool(AgentTool.ofMap("probe", "Probe ctx", Schema.object().build(), (args, ctx) -> {
                    childObservations.add(ctx.runContext().get(TENANT_ID) + "|"
                            + ctx.runContext().get(USER_ID) + "|"
                            + ctx.runContext().get(LOCAL_SECRET));
                    return ToolResult.text("probed");
                }))
                .build();

        FauxChatModel coordModel = new FauxChatModel()
                .enqueueToolCall("s1", Subagents.SPAWN_TOOL_NAME, Map.of("agent", "worker", "task", "first"))
                .enqueueToolCall("a1", Subagents.AWAIT_TOOL_NAME, Map.of("task_ids", List.of("sub-1")))
                .enqueueToolCall(
                        "s2",
                        Subagents.SPAWN_TOOL_NAME,
                        Map.of("agent", "worker", "task_id", "sub-1", "task", "second"))
                .enqueueToolCall("a2", Subagents.AWAIT_TOOL_NAME, Map.of("task_ids", List.of("sub-1")))
                .enqueueText("all-done");

        Agent coordinator = Agent.builder(coordModel)
                .plugin(Subagents.builder().agent("worker", "Worker", worker).build())
                .build();

        AgentResponse res = coordinator.stream("orchestrate")
                .context(TENANT_ID, "globex")
                .context(USER_ID, "u-99")
                .context(LOCAL_SECRET, "secret-local")
                .complete();

        assertThat(res.text()).isEqualTo("all-done");
        assertThat(childObservations).containsExactly("globex|u-99|null", "globex|u-99|null");
    }

    @Test
    void explicitContextOverridesInheritedAndNullRemovesStagedAttribute() {
        RunContext parent = new RunContext();
        parent.set(TENANT_ID, "parent-tenant");
        parent.set(USER_ID, "parent-user");
        parent.set(LOCAL_SECRET, "parent-local");

        AtomicReference<String> seen = new AtomicReference<>();
        Agent agent = Agent.builder(new FauxChatModel().enqueueText("ok"))
                .interceptor(AgentInterceptor.beforeRun(call -> {
                    seen.set(call.context().get(TENANT_ID) + "|"
                            + call.context().get(USER_ID) + "|" + call.context().get(LOCAL_SECRET));
                    return call;
                }))
                .build();

        agent.stream("hi")
                .inheritContext(parent)
                .context(TENANT_ID, "override-tenant")
                .context(USER_ID, null)
                .complete();

        assertThat(seen.get()).isEqualTo("override-tenant|null|null");
    }
}
