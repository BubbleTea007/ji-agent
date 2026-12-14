package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.SessionCheckpoint;
import io.github.bubbletea007.ji.core.UsageKey;

import static org.assertj.core.api.Assertions.assertThat;

class SessionCheckpointCodecTest {
    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void roundTripsCheckpointWithDecisionsUsageAndMetadata() {
        SessionCheckpoint checkpoint = new SessionCheckpoint(
                "run-1",
                SessionCheckpoint.Phase.CLAIMED,
                3,
                1,
                Map.of(new UsageKey("tool:worker", "test", "worker"), new Usage(4, 2, 0, 0, 0, 6)),
                Map.of(
                        "call-1",
                        Approval.Decision.approvedWithArguments(Map.of("path", "a.txt")),
                        "call-2",
                        Approval.Decision.deniedAndTerminate("not allowed")),
                Map.of("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"));

        SessionEntry entry = new SessionEntry.Checkpoint("cp-1", "parent-1", T, checkpoint);
        SessionEntry decoded = SessionEntry.fromJson(entry.toJson());

        assertThat(decoded).isInstanceOfSatisfying(SessionEntry.Checkpoint.class, c -> {
            assertThat(c.id()).isEqualTo("cp-1");
            assertThat(c.parentId()).isEqualTo("parent-1");
            assertThat(c.timestamp()).isEqualTo(T);
            assertThat(c.checkpoint()).isEqualTo(checkpoint);
        });
    }

    @Test
    void unknownEntryTypesPreserveTheCheckpointPayloadForOlderReaders() {
        String json = "{\"type\":\"future_checkpoint\",\"id\":\"u-1\",\"timestamp\":\"2026-01-01T00:00:00Z\","
                + "\"checkpoint\":{\"logicalRunId\":\"run-9\"}}";

        SessionEntry decoded = SessionEntry.fromJson(json);

        assertThat(decoded).isInstanceOfSatisfying(SessionEntry.Unknown.class, unknown -> {
            assertThat(unknown.rawType()).isEqualTo("future_checkpoint");
            assertThat(unknown.extra()).containsKey("checkpoint");
        });
    }
}
