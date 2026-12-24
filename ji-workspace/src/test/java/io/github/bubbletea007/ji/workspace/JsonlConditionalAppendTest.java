package io.github.bubbletea007.ji.workspace;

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
    void linearTailMatchRejectsNonTailLeafAndMissingFileCreatesNoPhantomFile() {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        // Failed conditional append on non-existent session must not create a 0-byte phantom file
        assertThat(store.appendIfLeaf("missing", "e1", List.of(entry("e2", "e1"))))
                .isFalse();
        assertThat(directory.resolve("missing.jsonl")).doesNotExist();

        assertThat(store.appendIfLeaf("s", null, List.of(entry("e1", null)))).isTrue();
        assertThat(store.appendIfLeaf("s", "e1", List.of(entry("e2", "e1")))).isTrue();
        store.append("s", entry("e3", "e2"));

        assertThat(store.appendIfLeaf("s", "e2", List.of(entry("e4", "e2")))).isFalse();
        assertThat(store.appendIfLeaf("s", "e3", List.of(entry("e4", "e3")))).isTrue();
        assertThat(store.load("s")).extracting(SessionEntry::id).containsExactly("e1", "e2", "e3", "e4");
    }

    @Test
    void updateHeaderRewritesLineOneAtomicallyWhilePreservingEntries() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionHeader original = SessionHeader.create("s", directory.toString(), null);
        store.writeHeader("s", original);
        for (int i = 0; i < 40; i++) {
            store.append("s", entry("e" + i, i == 0 ? null : "e" + (i - 1)));
        }

        SessionHeader renamed = original.withTitle("Sprint Review");
        store.updateHeader("s", renamed);

        Path file = directory.resolve("s.jsonl");
        if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(
                            java.nio.file.Files.getPosixFilePermissions(file)))
                    .isEqualTo("rw-------");
        }
        assertThat(store.loadHeader("s")).contains(renamed);
        assertThat(store.load("s")).hasSize(40);
        assertThat(store.load("s").getFirst().id()).isEqualTo("e0");
        assertThat(store.load("s").getLast().id()).isEqualTo("e39");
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
