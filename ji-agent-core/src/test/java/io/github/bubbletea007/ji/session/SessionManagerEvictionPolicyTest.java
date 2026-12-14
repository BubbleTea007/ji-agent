package io.github.bubbletea007.ji.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;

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

    @Test
    void newlyOpenedSessionSurvivesWhenCapacityIsHeldByARunningSession() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        AgentTool<?> blocking =
                AgentTool.ofMap("block", "Block", Schema.object().build(), (args, ctx) -> {
                    started.countDown();
                    release.acquireUninterruptibly();
                    return ToolResult.text("done");
                });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueToolCall("c1", "block", Map.of())
                .enqueueText("second")
                .enqueueText("first");
        Agent agent = Agent.builder(model).tool(blocking).build();

        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                        .maxActiveSessions(1)
                        .build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession first = manager.open("cap-running");
            Future<AgentResponse> future = executor.submit(() -> first.run("first"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            AgentSession second = manager.open("cap-new");
            assertThat(second.run("second").text()).isEqualTo("second");

            release.release();
            assertThat(future.get(10, TimeUnit.SECONDS).text()).isEqualTo("first");
        } finally {
            release.release();
        }
    }

    @Test
    void newlyForkedSessionSurvivesWhenCapacityIsHeldByARunningSession() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        AgentTool<?> blocking =
                AgentTool.ofMap("block", "Block", Schema.object().build(), (args, ctx) -> {
                    started.countDown();
                    release.acquireUninterruptibly();
                    return ToolResult.text("done");
                });
        FauxChatModel model = new FauxChatModel(ModelInfo.of("test", "m"))
                .enqueueText("seed")
                .enqueueToolCall("c1", "block", Map.of())
                .enqueueText("target")
                .enqueueText("first");
        Agent agent = Agent.builder(model).tool(blocking).build();

        try (SessionManager manager = SessionManager.builder(agent, SessionStore.inMemory())
                        .maxActiveSessions(1)
                        .build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession source = manager.open("cap-source");
            source.run("seed");
            source.close();

            AgentSession first = manager.open("cap-running");
            Future<AgentResponse> future = executor.submit(() -> first.run("first"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            AgentSession forked = manager.fork(source, null, "cap-fork");
            assertThat(forked.run("target").text()).isEqualTo("target");

            release.release();
            assertThat(future.get(10, TimeUnit.SECONDS).text()).isEqualTo("first");
        } finally {
            release.release();
        }
    }
}
