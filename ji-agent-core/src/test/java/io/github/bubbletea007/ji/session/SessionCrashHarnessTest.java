package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the crash-injection harness and the tree-derived pending oracle before the suspend/resume
 * state machine lands. These are the scaffolding for matrix rows 1 and 8.
 */
class SessionCrashHarnessTest {
    private static final String SESSION = "crash-1";
    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void injectedCrashKeepsCommittedPrefixAndDropsUncommittedTail() {
        CrashInjectingSessionStore store = new CrashInjectingSessionStore().failAfter(2);
        store.append(SESSION, entry("e1", null, Message.user("start")));
        store.append(SESSION, new SessionEntry.Message("e2", "e1", T, assistantWithTwoCalls()));

        assertThatThrownBy(() -> store.append(SESSION, entry("e3", "e2", Message.user("lost"))))
                .isInstanceOf(JiException.class);

        assertThat(store.injectedCrashes()).isEqualTo(1);
        assertThat(store.load(SESSION)).extracting(SessionEntry::id).containsExactly("e1", "e2");
    }

    @Test
    void assistantWithUnpairedToolCallsIsDetectedUntilResultsAreCommitted() {
        CrashInjectingSessionStore store = new CrashInjectingSessionStore();
        store.append(SESSION, entry("a1", null, Message.user("read two files")));
        store.append(SESSION, new SessionEntry.Message("a2", "a1", T, assistantWithTwoCalls()));

        List<SessionEntry> afterCrash = store.load(SESSION);
        assertThat(SessionCrashProbe.unpairedToolCallIds(afterCrash)).containsExactly("call-1", "call-2");
        assertThat(SessionCrashProbe.lastAssistantIdWithUnpaired(afterCrash)).contains("a2");

        store.append(
                SESSION, new SessionEntry.Message("a3", "a2", T, Message.toolResult("call-1", "read", "ok", false)));
        assertThat(SessionCrashProbe.unpairedToolCallIds(store.load(SESSION))).containsExactly("call-2");

        store.append(
                SESSION, new SessionEntry.Message("a4", "a3", T, Message.toolResult("call-2", "read", "ok", false)));
        assertThat(SessionCrashProbe.unpairedToolCallIds(store.load(SESSION))).isEmpty();
        assertThat(SessionCrashProbe.lastAssistantIdWithUnpaired(store.load(SESSION)))
                .isEmpty();
    }

    @Test
    void batchedAppendStopsAtInjectedBoundary() {
        CrashInjectingSessionStore store = new CrashInjectingSessionStore().failAfter(1);

        assertThatThrownBy(() -> store.appendAll(
                        SESSION,
                        List.of(
                                entry("b1", null, Message.user("one")),
                                entry("b2", "b1", Message.user("two")),
                                entry("b3", "b2", Message.user("three")))))
                .isInstanceOf(JiException.class);

        assertThat(store.load(SESSION)).extracting(SessionEntry::id).containsExactly("b1");
    }

    private static SessionEntry entry(String id, String parentId, Message message) {
        return new SessionEntry.Message(id, parentId, T, message);
    }

    private static Message.Assistant assistantWithTwoCalls() {
        return new Message.Assistant(
                List.of(
                        Content.toolCall("call-1", "read", Map.of("path", "a.txt")),
                        Content.toolCall("call-2", "read", Map.of("path", "b.txt"))),
                "test",
                "model",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null);
    }
}
