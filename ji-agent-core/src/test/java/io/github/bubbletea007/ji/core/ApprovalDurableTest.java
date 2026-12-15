package io.github.bubbletea007.ji.core;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Chain;
import io.github.bubbletea007.ji.ai.Content;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalDurableTest {

    @Test
    void durableApprovalSuspendsWithoutInvokingAHandler() {
        Approval approval = Approval.durable().forTools("read").build();

        ToolResult result = approval.interceptTool(
                AgentInterceptor.ToolCall.of("s", 1, Content.toolCall("c1", "read", Map.of("path", "a.txt"))),
                new Chain<>() {
                    @Override
                    public ToolResult proceed(AgentInterceptor.ToolCall call) {
                        return ToolResult.text("executed");
                    }
                });

        assertThat(result.isSuspended()).isTrue();
        assertThat(result.isError()).isFalse();
        assertThat(result.effect())
                .isInstanceOfSatisfying(
                        ToolResult.Effect.Suspend.class,
                        s -> assertThat(s.metadata()).containsEntry("toolCallId", "c1"));
    }
}
