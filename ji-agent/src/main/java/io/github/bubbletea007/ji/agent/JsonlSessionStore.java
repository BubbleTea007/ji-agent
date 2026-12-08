package io.github.bubbletea007.ji.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Append-only JSONL file-backed {@link SessionStore} storing a v1 {@link SessionHeader} on line 1
 * followed by {@link SessionEntry} tree nodes, with streaming single-pass reads, atomic batched
 * appends, fixed-stripe locking, strict session-ID validation, and self-healing crash-tail recovery.
 */
public final class JsonlSessionStore implements SessionStore {
    private static final int LOCK_STRIPES = 64;
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?");

    private final Path directory;
    private final ReentrantLock[] lockStripes = createStripes();

    private static ReentrantLock[] createStripes() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) locks[i] = new ReentrantLock();
        return locks;
    }

    public JsonlSessionStore(Path directory) {
        this.directory =
                Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
    }

    public Path directory() {
        return directory;
    }

    static String validateIdentifier(String value, String kind) {
        Objects.requireNonNull(value, kind);
        if (!isValidIdentifier(value)) {
            throw new IllegalArgumentException(
                    "Invalid " + kind + " (allowed [A-Za-z0-9._-], no leading/trailing punctuation): " + value);
        }
        return value;
    }

    static boolean isValidIdentifier(String value) {
        return value != null && !value.isBlank() && VALID_ID.matcher(value).matches();
    }

    @Override
    public Optional<SessionHeader> loadHeader(String sessionId) {
        return withLock(sessionId, "read header", file -> {
            if (!Files.isRegularFile(file)) return Optional.empty();
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line = nextNonBlank(reader);
                if (line == null) return Optional.empty();
                try {
                    return Optional.of(JsonCodec.read(line, SessionHeader.class));
                } catch (JiException e) {
                    return Optional.empty();
                }
            }
        });
    }

    @Override
    public void writeHeader(String sessionId, SessionHeader header) {
        Objects.requireNonNull(header, "header");
        withLock(sessionId, "write header", file -> {
            if (Files.isRegularFile(file) && Files.size(file) > 0) return null;
            appendRaw(file, JsonCodec.write(header) + "\n");
            return null;
        });
    }

    @Override
    public List<SessionEntry> load(String sessionId) {
        return withLock(sessionId, "read", file -> {
            if (!Files.isRegularFile(file)) return List.of();
            List<SessionEntry> result = new ArrayList<>();
            boolean truncatedTail = false;
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String current = nextNonBlank(reader);
                boolean first = true;
                while (current != null) {
                    String next = nextNonBlank(reader);
                    try {
                        SessionEntry entry = JsonCodec.read(current, SessionEntry.class);
                        if (!(first
                                && entry instanceof SessionEntry.Unknown u
                                && SessionHeader.TYPE.equals(u.rawType()))) {
                            result.add(entry);
                        }
                    } catch (JiException e) {
                        if (next == null) {
                            truncatedTail = true;
                            break;
                        }
                        throw e;
                    }
                    first = false;
                    current = next;
                }
            }
            if (truncatedTail) truncateTrailingCorruptLine(file);
            return List.copyOf(result);
        });
    }

    @Override
    public void append(String sessionId, SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        withLock(sessionId, "append", file -> {
            appendRaw(file, JsonCodec.write(entry) + "\n");
            return null;
        });
    }

    @Override
    public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) return;
        StringBuilder batch = new StringBuilder();
        for (SessionEntry entry : entries) {
            batch.append(JsonCodec.write(Objects.requireNonNull(entry, "entry")))
                    .append('\n');
        }
        withLock(sessionId, "append", file -> {
            appendRaw(file, batch.toString());
            return null;
        });
    }

    @Override
    public void delete(String sessionId) {
        withLock(sessionId, "delete", file -> {
            Files.deleteIfExists(file);
            return null;
        });
    }

    @Override
    public Set<String> listIds() {
        if (!Files.isDirectory(directory)) return Set.of();
        try (Stream<Path> files = Files.list(directory)) {
            return Set.copyOf(files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".jsonl"))
                    .map(n -> n.substring(0, n.length() - 6))
                    .filter(JsonlSessionStore::isValidIdentifier)
                    .toList());
        } catch (IOException e) {
            throw new JiException(JiException.Code.SESSION, "Cannot list sessions", e);
        }
    }

    private void appendRaw(Path file, String payload) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(
                file,
                payload,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
    }

    /** Truncates the incomplete trailing non-blank line so subsequent appends never concatenate onto garbage. */
    private static void truncateTrailingCorruptLine(Path file) {
        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = ch.size();
            if (size <= 0) return;
            ByteBuffer one = ByteBuffer.allocate(1);
            long pos = size - 1;
            // Skip any trailing whitespace/newlines after the corrupt line
            while (pos >= 0) {
                one.clear();
                ch.position(pos).read(one);
                byte b = one.get(0);
                if (b != '\n' && b != '\r' && b != ' ' && b != '\t') break;
                pos--;
            }
            // Walk back to the newline ending the previous valid line
            while (pos >= 0) {
                one.clear();
                ch.position(pos).read(one);
                if (one.get(0) == '\n') {
                    ch.truncate(pos + 1);
                    return;
                }
                pos--;
            }
            ch.truncate(0);
        } catch (IOException ignored) {
        }
    }

    private static String nextNonBlank(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.isBlank()) return line;
        }
        return null;
    }

    @FunctionalInterface
    private interface IoOp<R> {
        R run(Path file) throws IOException;
    }

    private <R> R withLock(String sessionId, String action, IoOp<R> op) {
        validateIdentifier(sessionId, "sessionId");
        ReentrantLock lock = lockStripes[(sessionId.hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
        lock.lock();
        try {
            return op.run(directory.resolve(sessionId + ".jsonl"));
        } catch (IOException e) {
            throw new JiException(JiException.Code.SESSION, "Cannot " + action + " session " + sessionId, e);
        } finally {
            lock.unlock();
        }
    }
}
