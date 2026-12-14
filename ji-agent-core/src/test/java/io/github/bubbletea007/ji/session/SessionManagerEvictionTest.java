package io.github.bubbletea007.ji.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentSession;

import static org.assertj.core.api.Assertions.assertThat;

class SessionManagerEvictionTest {

    @Test
    void evictsIdleSessionEmitsEvictedAndReopenLoadsHistory() {
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).enqueueText("hi");
        Agent agent = Agent.of(model, "sys");
        List<SessionEvent> events = new ArrayList<>();

        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .onEvent(events::add)
                .build()) {
            AgentSession first = manager.open("evict-2");
            first.run("hi");

            assertThat(manager.evictIfIdle("evict-2")).isTrue();
            assertThat(events).anyMatch(SessionEvent.Evicted.class::isInstance);
            assertThat(events).noneMatch(SessionEvent.Closed.class::isInstance);
            assertThat(manager.evictIfIdle("evict-2")).isFalse();

            AgentSession second = manager.open("evict-2");
            assertThat(second).isNotSameAs(first);
            assertThat(second.messages()).isNotEmpty();
            second.close();
        }
    }
}
