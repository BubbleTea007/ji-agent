package io.github.bubbletea007.ji.workspace;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Content;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonlSessionStoreTest {

    @TempDir
    Path workspace;

    @Test
    void jsonlSessionStoreSelfHealsCrashTailPreservesUnknownEntriesAndValidatesIds() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve(".sessions"));
        Agent agent = Agent.of(stubModel("ok", "after-heal"));
        try (SessionManager sessions = SessionManager.of(agent, store)) {
            try (AgentSession unused = sessions.open("unused_empty")) {
                assertThat(store.directory().resolve("unused_empty.jsonl")).doesNotExist();
            }
            assertThat(store.directory().resolve("unused_empty.jsonl")).doesNotExist();

            try (AgentSession s = sessions.open("valid_1.0")) {
                s.run("hi");
            }
        }
        Path file = store.directory().resolve("valid_1.0.jsonl");
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(store.directory())))
                    .isEqualTo("rwx------");
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                    .isEqualTo("rw-------");
        }
        Files.writeString(
                file,
                "{\"type\":\"future_metric\",\"id\":\"f1\",\"parentId\":null,\"timestamp\":\"2026-01-01T00:00:00Z\",\"score\":99}\n"
                        + "{\"type\":\"message\",\"id\":\"broken",
                StandardOpenOption.APPEND);

        var loaded = store.load("valid_1.0");
        assertThat(loaded).hasSize(3);
        assertThat(loaded.getLast()).isInstanceOfSatisfying(SessionEntry.Unknown.class, u -> {
            assertThat(u.rawType()).isEqualTo("future_metric");
            assertThat(u.extra()).containsEntry("score", 99);
        });
        store.append("valid_1.0", new SessionEntry.Message("after1", "f1", null, Message.user("recovered")));
        assertThat(store.load("valid_1.0")).hasSize(4);

        store.appendAll("batch_1", loaded);
        assertThat(store.load("batch_1")).hasSize(3);
        assertThatThrownBy(() -> store.load("../escape")).isInstanceOf(IllegalArgumentException.class);

        Path outsideSecret = Files.createTempFile("ji-session-escape-", ".jsonl");
        Path symlinkSession = store.directory().resolve("symlink_escape.jsonl");
        try {
            Files.writeString(outsideSecret, "DO_NOT_TOUCH\n");
            Files.createSymbolicLink(symlinkSession, outsideSecret);
            assertThat(store.listIds()).doesNotContain("symlink_escape");
            assertThatThrownBy(() -> store.append("symlink_escape", entry("i1", null)))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("symlink");
            assertThatThrownBy(() -> store.load("symlink_escape"))
                    .isInstanceOf(JiException.class)
                    .hasMessageContaining("symlink");
            assertThat(Files.readString(outsideSecret)).isEqualTo("DO_NOT_TOUCH\n");
        } finally {
            Files.deleteIfExists(symlinkSession);
            Files.deleteIfExists(outsideSecret);
        }

        JsonlSessionStore fsyncStore = new JsonlSessionStore(workspace.resolve(".sessions-fsync"), true);
        assertThat(fsyncStore.fsync()).isTrue();
        fsyncStore.writeHeader("sync_1", SessionHeader.create("sync_1", workspace.toString(), null));
        fsyncStore.append("sync_1", entry("e1", null));
        assertThat(fsyncStore.lastUpdatedAt("sync_1")).isPresent();
        assertThat(fsyncStore.load("sync_1")).hasSize(1);
    }

    @Test
    void storeTailHealingRemovesOnlyIncompleteTail() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve("heal-partial"));
        store.append("s1", entry("e1", null));
        Path file = store.directory().resolve("s1.jsonl");
        Files.write(
                file,
                "{\"type\":\"message\",\"id\":\"e2\"".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);

        assertThat(store.load("s1")).extracting(SessionEntry::id).containsExactly("e1");
        assertThat(Files.readString(file)).doesNotContain("\"e2\"");
    }

    @Test
    void storeLoadsWhitespaceOnlyFileAsEmpty() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve("heal-blank"));
        Files.createDirectories(store.directory());
        Path file = store.directory().resolve("s1.jsonl");
        Files.writeString(file, " \n\t\n");

        assertThat(store.load("s1")).isEmpty();
    }

    @Test
    void storeReportsInProcessLockConflictAsSessionError() throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(workspace.resolve("lock-conflict"));
        store.append("s1", entry("e1", null));
        Path lockFile = store.directory().resolve("s1.jsonl.lock");

        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            assertThatThrownBy(() -> store.append("s1", entry("e2", "e1")))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.SESSION));
        }
    }

    @Test
    void derivedStoreInstancesShareInProcessLocks() throws Exception {
        Path dir = workspace.resolve("shared-stripes");
        JsonlSessionStore first = new JsonlSessionStore(dir);
        JsonlSessionStore second = first.withFsync(true);
        int perThread = 40;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> writerA = pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) first.append("s1", entry("a" + i, null));
                return null;
            });
            Future<?> writerB = pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) second.append("s1", entry("b" + i, null));
                return null;
            });
            start.countDown();
            writerA.get(30, TimeUnit.SECONDS);
            writerB.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(first.load("s1")).hasSize(perThread * 2);
    }

    private static ChatModel stubModel(String... replies) {
        Queue<String> queue = new ArrayDeque<>(List.of(replies));
        ModelInfo info = new ModelInfo("stub", "stub-1", 128_000, false);
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public Message.Assistant chat(
                    Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
                String text = queue.isEmpty() ? "" : queue.poll();
                return new Message.Assistant(
                        List.of(Content.text(text)), info.provider(), info.id(), Usage.ZERO, StopReason.STOP, null);
            }
        };
    }

    private static SessionEntry.Message entry(String id, String parentId) {
        return new SessionEntry.Message(id, parentId, Instant.now(), Message.user(id));
    }
}
