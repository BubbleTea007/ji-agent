package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentSession.PendingPhase;
import io.github.bubbletea007.ji.core.AgentSession.PendingToolCall;
import io.github.bubbletea007.ji.core.AgentSession.ResumeInput;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end P1: a real run suspends via a tool result, the session is evicted, reopened from the
 * store, and resumed through {@code submitActions}.
 */
class SuspendResumeE2ETest {

    @Test
    void runSuspendsEvictsReopensAndResumes() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("c1", "read", Map.of("path", "a.txt"))),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable()
                        .when(call -> "read".equals(call.toolCall().name()))
                        .build())
                .build();
        List<SessionEvent> events = new ArrayList<>();

        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .onEvent(events::add)
                .build()) {
            AgentSession session = manager.open("e2e");
            AgentResponse response = session.run("go");

            assertThat(response.isSuspended()).isTrue();
            assertThat(session.pendingExecution())
                    .get()
                    .extracting(AgentSession.PendingExecution::phase)
                    .isEqualTo(PendingPhase.SUSPENDED);
            assertThat(session.pendingExecution().get().toolCalls())
                    .extracting(PendingToolCall::toolCallId)
                    .containsExactly("c1");
            assertThatThrownBy(() -> session.run("again"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("pending");
            assertThatThrownBy(session::resume).isInstanceOf(JiException.class).hasMessageContaining("suspended");

            assertThat(manager.evictIfIdle("e2e")).isTrue();
            assertThat(events).anyMatch(SessionEvent.Evicted.class::isInstance);

            AgentSession reopened = manager.open("e2e");
            assertThat(reopened.pendingExecution())
                    .get()
                    .extracting(AgentSession.PendingExecution::phase)
                    .isEqualTo(PendingPhase.SUSPENDED);

            AgentResponse resumed = reopened.resume(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();

            assertThat(resumed.text()).isEqualTo("done");
            assertThat(reopened.pendingExecution()).isEmpty();
            reopened.close();
        }
    }

    @Test
    void parallelBatchKeepsSafeResultsAndCollectsSuspendedCalls() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueue(new Message.Assistant(
                        List.of(
                                Content.toolCall("c1", "read", Map.of("path", "a.txt")),
                                Content.toolCall("c2", "list", Map.of())),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .tool(listTool())
                .interceptor(Approval.durable()
                        .when(call -> "read".equals(call.toolCall().name()))
                        .build())
                .toolExecutionMode(Agent.ToolExecutionMode.PARALLEL)
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("parallel");
            AgentResponse response = session.run("go");

            assertThat(response.isSuspended()).isTrue();
            assertThat(session.pendingExecution().orElseThrow().toolCalls())
                    .extracting(PendingToolCall::toolCallId)
                    .containsExactly("c1");
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .extracting(Message.ToolResult::toolCallId)
                    .containsExactly("c2");

            AgentResponse resumed = session.resume(
                            new ResumeInput(List.of(), Map.of("c1", Approval.Decision.approved())))
                    .complete();

            assertThat(resumed.text()).isEqualTo("done");
            assertThat(session.pendingExecution()).isEmpty();
        }
    }

    @Test
    void externalToolResultResumesWithoutExecutingTheTool() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueue(new Message.Assistant(
                        List.of(Content.toolCall("c1", "read", Map.of("path", "a.txt"))),
                        "test",
                        "m",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null))
                .enqueueText("done");
        Agent agent = Agent.builder(model)
                .tool(readTool())
                .interceptor(Approval.durable()
                        .when(call -> "read".equals(call.toolCall().name()))
                        .build())
                .build();

        try (SessionManager manager =
                SessionManager.builder(agent, SessionStore.inMemory()).build()) {
            AgentSession session = manager.open("external");
            assertThat(session.run("go").isSuspended()).isTrue();

            AgentResponse resumed = session.resume(new ResumeInput(
                            List.of(Message.toolResult("c1", "read", "client result", false)), Map.of()))
                    .complete();

            assertThat(resumed.text()).isEqualTo("done");
            assertThat(session.messages())
                    .filteredOn(Message.ToolResult.class::isInstance)
                    .map(Message.ToolResult.class::cast)
                    .anySatisfy(result -> {
                        assertThat(result.toolCallId()).isEqualTo("c1");
                        assertThat(result.content()).contains(Content.text("client result"));
                    });
        }
    }

    private static AgentTool<?> readTool() {
        return AgentTool.ofMap(
                "read",
                "Read a file",
                Schema.object().required("path", Schema.string("path")).build(),
                (args, ctx) -> ToolResult.text("content"));
    }

    private static AgentTool<?> listTool() {
        return AgentTool.ofMap(
                "list",
                "List files",
                Schema.object().optional("path", Schema.string("path")).build(),
                (args, ctx) -> ToolResult.text("listed"));
    }
}
