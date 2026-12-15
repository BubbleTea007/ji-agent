package io.github.bubbletea007.ji.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Append-only JSONL file-backed {@link SessionStore} storing a v1 {@link SessionHeader} on line 1
 * followed by {@link SessionEntry} tree nodes, with streaming single-pass reads, batched appends,
 * per-JVM stripe locking combined with cross-process {@link FileChannel#lock()} mutual exclusion,
 * optional {@code fsync}, strict session-ID validation, symlink rejection, O(1) mtime lookups, and
 * self-healing recovery of truncated trailing lines after a process crash.
 */
public final class JsonlSessionStore implements SessionStore {
    private static final int LOCK_STRIPES = 64;
    private static final ReentrantLock[] LOCK_STRIPES_ARRAY = createStripes();
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?");

    private final Path directory;
    private final boolean fsync;

    private static ReentrantLock[] createStripes() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) locks[i] = new ReentrantLock();
        return locks;
    }

    public JsonlSessionStore(Path directory) {
        this(directory, false);
    }

    public JsonlSessionStore(Path directory, boolean fsync) {
        this.directory =
                Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.fsync = fsync;
    }

    public Path directory() {
        return directory;
    }

    public boolean fsync() {
        return fsync;
    }

    public JsonlSessionStore withFsync(boolean value) {
        return new JsonlSessionStore(directory, value);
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
            ensureNoSymlink(file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            try (var reader = new BufferedReader(new InputStreamReader(
                    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
                String line = nextNonBlank(reader);
                if (line == null) return Optional.empty();
                try {
                    return Optional.of(SessionHeader.fromJson(line));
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
            ensureNoSymlink(file);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) > 0) return null;
            appendRaw(file, header.toJson() + "\n");
            return null;
        });
    }

    @Override
    public List<SessionEntry> load(String sessionId) {
        return withLock(sessionId, "read", file -> readSession(file).entries());
    }

    @Override
    public SessionStore.SessionData loadSession(String sessionId) {
        return withLock(sessionId, "read", this::readSession);
    }

    private SessionStore.SessionData readSession(Path file) throws IOException {
        ensureNoSymlink(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new SessionStore.SessionData(Optional.empty(), List.of());
        }
        Optional<SessionHeader> header = Optional.empty();
        List<SessionEntry> result = new ArrayList<>();
        boolean truncatedTail = false;
        try (var reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
            String current = nextNonBlank(reader);
            if (current != null) {
                try {
                    header = Optional.of(SessionHeader.fromJson(current));
                    current = nextNonBlank(reader);
                } catch (JiException headerError) {
                    // Headerless or legacy first-entry line: parse it as an ordinary entry below.
                }
            }
            while (current != null) {
                String next = nextNonBlank(reader);
                try {
                    SessionEntry entry = SessionEntry.fromJson(current);
                    if (!(header.isEmpty()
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
                current = next;
            }
        }
        if (truncatedTail) truncateTrailingCorruptLine(file);
        return new SessionStore.SessionData(header, result);
    }

    @Override
    public void append(String sessionId, SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        withLock(sessionId, "append", file -> {
            appendRaw(file, entry.toJson() + "\n");
            return null;
        });
    }

    @Override
    public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) return;
        StringBuilder batch = new StringBuilder();
        for (SessionEntry entry : entries) {
            batch.append(Objects.requireNonNull(entry, "entry").toJson()).append('\n');
        }
        withLock(sessionId, "append", file -> {
            appendRaw(file, batch.toString());
            return null;
        });
    }

    @Override
    public boolean supportsConditionalAppend() {
        return true;
    }

    @Override
    public boolean appendIfLeaf(String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        StringBuilder batch = new StringBuilder();
        for (SessionEntry entry : entries) {
            batch.append(Objects.requireNonNull(entry, "entry").toJson()).append('\n');
        }
        return withLock(
                sessionId, "conditional append", file -> conditionalAppendRaw(file, expectedLeafId, batch.toString()));
    }

    @Override
    public boolean leaseSupported() {
        return false;
    }

    @Override
    public void delete(String sessionId) {
        withLock(sessionId, "delete", file -> {
            Files.deleteIfExists(file);
            return null;
        });
    }

    @Override
    public Optional<Instant> lastUpdatedAt(String sessionId) {
        return withLock(sessionId, "read updatedAt", file -> {
            ensureNoSymlink(file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            return Optional.of(
                    Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant());
        });
    }

    @Override
    public Set<String> listIds() {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return Set.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return Set.copyOf(files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".jsonl"))
                    .map(n -> n.substring(0, n.length() - 6))
                    .filter(JsonlSessionStore::isValidIdentifier)
                    .toList());
        } catch (IOException e) {
            throw new JiException(JiException.Code.SESSION, "Cannot list sessions", e);
        }
    }

    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = PosixFilePermissions.fromString("rw-------");

    private void ensureNoSymlink(Path file) throws IOException {
        if (Files.isSymbolicLink(directory)) {
            throw new JiException(JiException.Code.SESSION, "Refusing to use symlink session directory: " + directory);
        }
        if (Files.isSymbolicLink(file)) {
            throw new JiException(JiException.Code.SESSION, "Refusing to follow symlink session file: " + file);
        }
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Path realDir = directory.toRealPath();
            Path realFile = file.toRealPath();
            if (!realFile.startsWith(realDir)) {
                throw new JiException(JiException.Code.SESSION, "Session file escapes store directory: " + file);
            }
        }
    }

    private void appendRaw(Path file, String payload) throws IOException {
        ensureFile(file);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = openChannelNoFollow(
                        file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
                FileLock ignored = ch.lock()) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
            if (fsync) ch.force(false);
        }
    }

    private void ensureFile(Path file) throws IOException {
        ensureNoSymlink(file);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS));
            } catch (UnsupportedOperationException e) {
                Files.createDirectories(directory);
            }
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS));
            } catch (FileAlreadyExistsException | UnsupportedOperationException ignored) {
            }
        }
        ensureNoSymlink(file);
    }

    private boolean conditionalAppendRaw(Path file, String expectedLeafId, String payload) throws IOException {
        ensureFile(file);
        try (FileChannel ch = openChannelNoFollow(
                        file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                FileLock ignored = ch.lock()) {
            if (!isChildlessLeafLocked(ch, expectedLeafId)) return false;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            ch.position(ch.size());
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
            if (fsync) ch.force(false);
            return true;
        }
    }

    private static boolean isChildlessLeafLocked(FileChannel ch, String expectedLeafId) throws IOException {
        if (ch.size() <= 0) return expectedLeafId == null;
        ch.position(0);
        BufferedReader reader =
                new BufferedReader(new InputStreamReader(Channels.newInputStream(ch), StandardCharsets.UTF_8));
        boolean any = false;
        boolean found = false;
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.strip();
            if (line.isEmpty()) continue;
            SessionEntry entry;
            try {
                entry = SessionEntry.fromJson(line);
            } catch (JiException e) {
                return false;
            }
            if (entry instanceof SessionEntry.Unknown unknown && SessionHeader.TYPE.equals(unknown.rawType())) {
                continue;
            }
            any = true;
            if (expectedLeafId == null) return false;
            if (expectedLeafId.equals(entry.id())) found = true;
            if (expectedLeafId.equals(entry.parentId())) return false;
        }
        return expectedLeafId == null ? !any : found;
    }

    private static FileChannel openChannelNoFollow(Path file, OpenOption... options) throws IOException {
        Set<OpenOption> opts = new LinkedHashSet<>(Arrays.asList(options));
        opts.add(LinkOption.NOFOLLOW_LINKS);
        try {
            return FileChannel.open(file, opts);
        } catch (UnsupportedOperationException e) {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                throw new IOException("Filesystem refused NOFOLLOW_LINKS on POSIX platform: " + file, e);
            }
            if (Files.isSymbolicLink(file)) {
                throw new IOException("Refusing to follow symbolic link: " + file);
            }
            opts.remove(LinkOption.NOFOLLOW_LINKS);
            return FileChannel.open(file, opts);
        }
    }

    /**
     * Best-effort truncation of an incomplete trailing line. The decision is re-validated under the
     * exclusive file lock: if the last line now parses as a complete {@link SessionEntry}, a
     * concurrent writer finished it after this reader's stale snapshot and nothing is truncated.
     */
    void truncateTrailingCorruptLine(Path file) {
        try (FileChannel ch = openChannelNoFollow(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
                FileLock ignored = ch.lock()) {
            long size = ch.size();
            if (size <= 0) return;
            long contentEnd = lastContentByteOffset(ch, size);
            if (contentEnd < 0) {
                ch.truncate(0);
                if (fsync) ch.force(false);
                return;
            }
            long lineStart = lastNewlineOffset(ch, contentEnd) + 1;
            if (lineIsComplete(ch, lineStart, contentEnd + 1)) return;
            ch.truncate(lineStart);
            if (fsync) ch.force(false);
        } catch (OverlappingFileLockException ignored) {
            // Another lock holder inside this JVM owns the file; self-healing is not our job here.
        } catch (IOException ignored) {
        }
    }

    private static final int REVERSE_SCAN_BLOCK = 4096;

    /** Returns the offset of the last byte that is not JSONL-insignificant whitespace, or {@code -1}. */
    private static long lastContentByteOffset(FileChannel ch, long size) throws IOException {
        long found = scanBackward(ch, size - 1, b -> b != '\n' && b != '\r' && b != ' ' && b != '\t');
        return found < 0 ? -1 : found;
    }

    /** Returns the offset of the newline terminating the previous line, or {@code -1} when absent. */
    private static long lastNewlineOffset(FileChannel ch, long contentEnd) throws IOException {
        return scanBackward(ch, contentEnd - 1, b -> b == '\n');
    }

    @FunctionalInterface
    private interface BytePredicate {
        boolean test(byte value);
    }

    private static long scanBackward(FileChannel ch, long endInclusive, BytePredicate predicate) throws IOException {
        long pos = endInclusive;
        ByteBuffer buf = ByteBuffer.allocate(REVERSE_SCAN_BLOCK);
        while (pos >= 0) {
            long start = Math.max(0, pos - REVERSE_SCAN_BLOCK + 1);
            int len = (int) (pos - start + 1);
            buf.clear();
            buf.limit(len);
            long readPos = start;
            while (buf.hasRemaining()) {
                int read = ch.read(buf, readPos);
                if (read < 0) break;
                readPos += read;
            }
            int filled = buf.position();
            for (int i = filled - 1; i >= 0; i--) {
                if (predicate.test(buf.get(i))) return start + i;
            }
            pos = start - 1;
        }
        return -1;
    }

    /** Re-parses the last line under the lock; a successful parse means a peer completed the write. */
    private static boolean lineIsComplete(FileChannel ch, long start, long end) throws IOException {
        int length = Math.toIntExact(end - start);
        if (length <= 0) return false;
        ByteBuffer buf = ByteBuffer.allocate(length);
        ch.position(start);
        while (buf.hasRemaining() && ch.read(buf) >= 0) {
            // FileChannel.read may perform short reads; keep filling.
        }
        String line = new String(buf.array(), 0, buf.position(), StandardCharsets.UTF_8).strip();
        if (line.isEmpty()) return false;
        try {
            SessionEntry.fromJson(line);
            return true;
        } catch (JiException e) {
            return false;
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
        Path file = directory.resolve(sessionId + ".jsonl");
        ReentrantLock lock = LOCK_STRIPES_ARRAY[(file.toString().hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
        lock.lock();
        try {
            return op.run(file);
        } catch (OverlappingFileLockException e) {
            throw new JiException(
                    JiException.Code.SESSION,
                    "Session file " + file + " is already locked by another holder inside this JVM",
                    e);
        } catch (IOException e) {
            throw new JiException(JiException.Code.SESSION, "Cannot " + action + " session " + sessionId, e);
        } finally {
            lock.unlock();
        }
    }
}
