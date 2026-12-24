package io.github.bubbletea007.ji.session;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.Message;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionStoreConditionalAppendTest {
    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void inMemoryConditionalAppendRejectsStaleLeaf() {
        SessionStore store = SessionStore.inMemory();
        assertThat(store.supportsConditionalAppend()).isTrue();

        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", "e1", List.of(entry("e2", "e1")))).isTrue();
        assertThat(store.appendIfLeaf("s", "e1", List.of(entry("e3", "e1")))).isFalse();

        assertThat(store.load("s")).extracting(SessionEntry::id).containsExactly("e1", "e2");
    }

    @Test
    void nullExpectedLeafIsOnlyValidForAnEmptySession() {
        SessionStore store = SessionStore.inMemory();
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e2", null)))).isFalse();

        SessionStore headerOnly = SessionStore.inMemory();
        headerOnly.writeHeader("h", SessionHeader.create("h", "/tmp", null));
        assertThat(headerOnly.appendIfLeaf("h", null, List.of(entry("e1", null))))
                .isTrue();
    }

    @Test
    void linearTailMatchRejectsNonTailLeaf() {
        SessionStore store = SessionStore.inMemory();
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", "e1", List.of(entry("e2", "e1")))).isTrue();
        store.append("s", entry("e3", "e2"));

        assertThat(store.appendIfLeaf("s", "e2", List.of(entry("e4", "e2")))).isFalse();
        assertThat(store.appendIfLeaf("s", "e3", List.of(entry("e4", "e3")))).isTrue();
        assertThat(store.load("s")).extracting(SessionEntry::id).containsExactly("e1", "e2", "e3", "e4");
    }

    @Test
    void defaultStoreFailsClosed() {
        SessionStore legacy = new SessionStore() {
            @Override
            public SessionData loadSession(String sessionId) {
                return new SessionData(java.util.Optional.empty(), List.of());
            }

            @Override
            public void appendAll(String sessionId, List<? extends SessionEntry> entries) {}

            @Override
            public void delete(String sessionId) {}

            @Override
            public Set<String> listIds() {
                return Set.of();
            }
        };

        assertThat(legacy.supportsConditionalAppend()).isFalse();
        assertThatThrownBy(() -> legacy.appendIfLeaf("s", null, List.of(entry("e1", null))))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static SessionEntry entry(String id, String parentId) {
        return new SessionEntry.Message(id, parentId, T, Message.user(id));
    }
}
