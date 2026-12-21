package io.github.bubbletea007.ji.session.jsonl;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionStore;

import static org.assertj.core.api.Assertions.assertThat;

class JsonlSessionStoreLoadSessionTest {

    @TempDir
    Path dir;

    @Test
    void loadSessionReadsHeaderAndEntriesAndSelfHealsTruncatedTailOnce() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(dir);
        store.writeHeader("s1", SessionHeader.create("s1", "/workspace", null));
        store.append("s1", new SessionEntry.Message("e1", null, null, Message.user("go")));
        store.append(
                "s1",
                new SessionEntry.Message(
                        "e2",
                        "e1",
                        null,
                        new Message.Assistant(
                                List.of(Content.text("answer")), "test", "m", Usage.ZERO, StopReason.STOP, null)));

        SessionStore.SessionData data = store.loadSession("s1");
        assertThat(data.exists()).isTrue();
        assertThat(data.header()).isPresent();
        assertThat(data.header().get().cwd()).isEqualTo("/workspace");
        assertThat(data.entries()).extracting(SessionEntry::id).containsExactly("e1", "e2");
        assertThat(store.load("s1")).extracting(SessionEntry::id).containsExactly("e1", "e2");

        Path file = dir.resolve("s1.jsonl");
        String original = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(
                file,
                "{\"type\":\"message\",\"id\":\"broken" + "x".repeat(10_000),
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);

        SessionStore.SessionData healed = store.loadSession("s1");
        assertThat(healed.entries()).extracting(SessionEntry::id).containsExactly("e1", "e2");
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(original);
    }

    @Test
    void loadSessionReportsMissingSessionAsNonExisting() {
        JsonlSessionStore store = new JsonlSessionStore(dir);
        SessionStore.SessionData data = store.loadSession("absent");
        assertThat(data.exists()).isFalse();
        assertThat(data.header()).isEmpty();
        assertThat(data.entries()).isEmpty();
    }
}
