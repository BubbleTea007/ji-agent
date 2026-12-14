package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentSessionEvictionTest {

    @Test
    void evictionIsAtomicAndNeverAbortsInFlightRun() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m")).onRequest((prompt, options) -> {
            started.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test stalled");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return assistant("ok");
        });
        Agent agent = Agent.of(model, "sys");

        try (AgentSession session = agent.newSession("evict-1")) {
            CompletableFuture<AgentResponse> running = CompletableFuture.supplyAsync(() -> session.run("go"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(session.isRunning()).isTrue();

            assertThat(session.evictIfIdle()).isFalse();
            assertThat(running.isDone()).isFalse();

            release.countDown();
            assertThat(running.get(5, TimeUnit.SECONDS).text()).isEqualTo("ok");

            assertThat(session.evictIfIdle()).isTrue();
            assertThat(session.evictIfIdle()).isFalse();
            assertThatThrownBy(() -> session.run("again"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        }
    }

    private static Message.Assistant assistant(String text) {
        return new Message.Assistant(List.of(Content.text(text)), "test", "m", Usage.ZERO, StopReason.STOP, null);
    }
}
