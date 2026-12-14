package io.github.bubbletea007.ji.agent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;

import static org.assertj.core.api.Assertions.assertThat;

class JsonlConditionalAppendTest {
    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path directory;

    @Test
    void rejectsStaleLeafAndSeesWritesFromAnotherStoreInstance() {
        JsonlSessionStore first = new JsonlSessionStore(directory);
        JsonlSessionStore second = new JsonlSessionStore(directory);

        assertThat(first.supportsConditionalAppend()).isTrue();
        assertThat(first.leaseSupported()).isFalse();
        assertThat(first.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(second.appendIfLeaf("s", "e1", List.of(entry("e2", "e1")))).isTrue();
        assertThat(first.appendIfLeaf("s", "e1", List.of(entry("e3", "e1")))).isFalse();

        assertThat(first.load("s")).extracting(SessionEntry::id).containsExactly("e1", "e2");
    }

    @Test
    void nullExpectedLeafRejectsNonEmptySession() {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e2", null)))).isFalse();
    }

    @Test
    void childlessNonLastLeafAppendsStructurally() {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", "e1", List.of(entry("e2", "e1")))).isTrue();
        store.append("s", entry("e3", "e1"));

        assertThat(store.appendIfLeaf("s", "e2", List.of(entry("e4", "e2")))).isTrue();
        assertThat(store.appendIfLeaf("s", "e2", List.of(entry("e5", "e2")))).isFalse();
        assertThat(store.load("s")).extracting(SessionEntry::id).containsExactly("e1", "e2", "e3", "e4");
    }

    @Test
    void headerOnlyFileHasNoLeafSoNullExpectedLeafAppends() {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        store.writeHeader("s", SessionHeader.create("s", directory.toString(), null));

        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.load("s")).extracting(SessionEntry::id).containsExactly("e1");
    }

    private static SessionEntry entry(String id, String parentId) {
        return new SessionEntry.Message(id, parentId, T, Message.user(id));
    }
}
