package io.github.bubbletea007.ji.core;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultSuspendedTest {

    @Test
    void suspendedIsNotErrorTerminatingOrUsageBearing() {
        ToolResult result = ToolResult.suspended("need client input", Map.of("toolCallId", "c1", "tool", "read"));

        assertThat(result.isSuspended()).isTrue();
        assertThat(result.isError()).isFalse();
        assertThat(result.effect())
                .isInstanceOfSatisfying(
                        ToolResult.Effect.Suspend.class,
                        s -> assertThat(s.metadata()).containsEntry("toolCallId", "c1"));
        assertThat(result.text()).isEqualTo("need client input");
    }
}
