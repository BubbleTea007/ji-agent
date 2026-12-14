package io.github.bubbletea007.ji.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.core.Agent;

import static org.assertj.core.api.Assertions.assertThat;

class SessionManagerEvictionPolicyTest {

    @Test
    void evictIdleOlderThanEvictsOnlyIdleSessions() throws Exception {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "sys");
        List<SessionEvent> events = new ArrayList<>();
        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .onEvent(events::add)
                .build()) {
            manager.open("idle-a");
            manager.open("idle-b");
            Thread.sleep(15);

            assertThat(manager.evictIdleOlderThan(Duration.ofMillis(5))).isEqualTo(2);
            assertThat(events.stream()
                            .filter(SessionEvent.Evicted.class::isInstance)
                            .count())
                    .isEqualTo(2);
            assertThat(events).noneMatch(SessionEvent.Closed.class::isInstance);
        }
    }

    @Test
    void maxActiveSessionsEvictsOldestIdleOnOpen() throws Exception {
        Agent agent = Agent.of(new FauxChatModel(ModelInfo.of("test", "m")), "sys");
        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                .maxActiveSessions(1)
                .build()) {
            manager.open("cap-a");
            Thread.sleep(5);
            manager.open("cap-b");

            assertThat(manager.evictIfIdle("cap-a")).isFalse();
            assertThat(manager.evictIfIdle("cap-b")).isTrue();
        }
    }
}
