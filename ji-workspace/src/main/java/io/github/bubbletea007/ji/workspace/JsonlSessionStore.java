package io.github.bubbletea007.ji.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 * followed by linear {@link SessionEntry} records, with cross-process {@link FileLock} mutual
 * exclusion on a dedicated {@code .lock} file (surviving atomic header renames), O(1) tail-leaf
 * verification for conditional appends, optional {@code fsync}, strict session-ID validation,
 * symlink rejection, owner-only POSIX permissions, and self-healing recovery of truncated trailing
 * lines after a process crash.
 */
@SuppressWarnings("try")
public final class JsonlSessionStore implements SessionStore {
    private static final int LOCK_STRIPES = 64;
    private static final ReentrantLock[] LOCK_STRIPES_ARRAY = createStripes();
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?");
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = PosixFilePermissions.fromString("rw-------");
    private static final int TAIL_READ_INITIAL = 8192;
    private static final int COPY_BUFFER_BYTES = 8192;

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
        return withLock(sessionId, "read header", false, (file, lockHeld) -> {
            ensureNoSymlink(file);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            try (FileChannel ch = openChannelNoFollow(file, StandardOpenOption.READ)) {
                LineReader reader = new LineReader(ch);
                LineSlice first = reader.nextNonBlank();
                if (first == null) return Optional.empty();
                try {
                    return Optional.of(SessionHeader.fromJson(first.text()));
                } catch (JiException e) {
                    return Optional.empty();
                }
            }
        });
    }

    @Override
    public void writeHeader(String sessionId, SessionHeader header) {
        Objects.requireNonNull(header, "header");
        withLock(sessionId, "write header", true, (file, lockHeld) -> {
            ensureFile(file);
            try (FileChannel ch = openChannelNoFollow(
                    file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                if (ch.size() > 0) return null;
                writeAll(ch, (header.toJson() + "\n").getBytes(StandardCharsets.UTF_8));
                if (fsync) ch.force(true);
            }
            fsyncDirectoryQuietly();
            return null;
        });
    }

    @Override
    public void updateHeader(String sessionId, SessionHeader header) {
        Objects.requireNonNull(header, "header");
        withLock(sessionId, "update header", true, (file, lockHeld) -> {
            ensureFile(file);
            Path tmp = directory.resolve(sessionId + ".jsonl.tmp." + System.nanoTime());
            byte[] headerBytes = (header.toJson() + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileChannel ch = openChannelNoFollow(
                    file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                long restOffset = 0;
                if (ch.size() > 0) {
                    LineReader reader = new LineReader(ch);
                    LineSlice first = reader.nextNonBlank();
                    if (first != null) {
                        try {
                            SessionHeader.fromJson(first.text());
                            restOffset = first.endOffset();
                        } catch (JiException notHeader) {
                            restOffset = 0;
                        }
                    }
                }
                createPrivateFile(tmp);
                try (FileChannel out = openChannelNoFollow(
                        tmp,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    writeAll(out, headerBytes);
                    copyRange(ch, restOffset, out);
                    if (fsync) out.force(true);
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    fsyncDirectoryQuietly();
                } catch (FileSystemException e) {
                    rewriteLockedChannel(tmp, ch);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return null;
        });
    }

    private void rewriteLockedChannel(Path tmp, FileChannel target) throws IOException {
        try (FileChannel src = openChannelNoFollow(tmp, StandardOpenOption.READ)) {
            target.position(0);
            long copied = copyRange(src, 0, target);
            target.truncate(copied);
            if (fsync) target.force(true);
        }
    }

    private static long copyRange(FileChannel src, long startOffset, FileChannel dst) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(COPY_BUFFER_BYTES);
        long pos = startOffset;
        long total = 0;
        while (true) {
            buf.clear();
            int n = src.read(buf, pos);
            if (n < 0) break;
            if (n == 0) continue;
            pos += n;
            buf.flip();
            while (buf.hasRemaining()) {
                total += dst.write(buf);
            }
        }
        return total;
    }

    @Override
    public SessionStore.SessionData loadSession(String sessionId) {
        validateIdentifier(sessionId, "sessionId");
        Path file = directory.resolve(sessionId + ".jsonl");
        Path lf = lockFile(sessionId);
        ReentrantLock lock = LOCK_STRIPES_ARRAY[(file.toString().hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
        lock.lock();
        try {
            long[] truncateAt = {-1L};
            SessionStore.SessionData data;
            if (!Files.exists(lf, LinkOption.NOFOLLOW_LINKS)) {
                data = readSessionLocked(file, truncateAt);
            } else {
                ensureNoSymlink(lf);
                try (FileChannel lockCh = openChannelNoFollow(lf, StandardOpenOption.READ);
                        FileLock ignored = lockCh.lock(0L, Long.MAX_VALUE, true)) {
                    data = readSessionLocked(file, truncateAt);
                }
            }
            // Shared lock is now released before acquiring an exclusive lock to heal the trailing line.
            if (truncateAt[0] >= 0) truncateTrailingCorruptLine(file, sessionId, truncateAt[0]);
            return data;
        } catch (OverlappingFileLockException e) {
            throw new JiException(
                    JiException.Code.SESSION,
                    "Session file " + file + " is already locked by another holder inside this JVM",
                    e);
        } catch (IOException e) {
            throw new JiException(JiException.Code.SESSION, "Cannot read session " + sessionId, e);
        } finally {
            lock.unlock();
        }
    }

    private SessionStore.SessionData readSessionLocked(Path file, long[] truncateAt) throws IOException {
        ensureNoSymlink(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new SessionStore.SessionData(Optional.empty(), List.of());
        }
        Optional<SessionHeader> header = Optional.empty();
        List<SessionEntry> result = new ArrayList<>();
        try (FileChannel ch = openChannelNoFollow(file, StandardOpenOption.READ)) {
            LineReader reader = new LineReader(ch);
            long lastGoodOffset = 0;
            LineSlice current = reader.nextNonBlank();
            if (current != null) {
                try {
                    header = Optional.of(SessionHeader.fromJson(current.text()));
                    lastGoodOffset = current.endOffset();
                    current = reader.nextNonBlank();
                } catch (JiException headerError) {
                    // Headerless or legacy first-entry line: parse as an ordinary entry below.
                }
            }
            while (current != null) {
                LineSlice next = reader.nextNonBlank();
                try {
                    SessionEntry entry = SessionEntry.fromJson(current.text());
                    if (!(header.isEmpty()
                            && entry instanceof SessionEntry.Unknown u
                            && SessionHeader.TYPE.equals(u.rawType()))) {
                        result.add(entry);
                    }
                    lastGoodOffset = current.endOffset();
                } catch (JiException e) {
                    if (next == null) {
                        truncateAt[0] = lastGoodOffset;
                        break;
                    }
                    throw e;
                }
                current = next;
            }
        }
        return new SessionStore.SessionData(header, result);
    }

    @Override
    public void appendAll(String sessionId, List<? extends SessionEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) return;
        StringBuilder batch = new StringBuilder();
        for (SessionEntry entry : entries) {
            batch.append(Objects.requireNonNull(entry, "entry").toJson()).append('\n');
        }
        withLock(sessionId, "append", true, (file, lockHeld) -> {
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
        if (entries.isEmpty()) {
            return withLock(sessionId, "conditional append", false, (file, lockHeld) -> {
                ensureNoSymlink(file);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    return expectedLeafId == null;
                }
                try (FileChannel ch = openChannelNoFollow(file, StandardOpenOption.READ)) {
                    return matchesTailLocked(ch, expectedLeafId);
                }
            });
        }
        StringBuilder batch = new StringBuilder();
        for (SessionEntry entry : entries) {
            batch.append(Objects.requireNonNull(entry, "entry").toJson()).append('\n');
        }
        return withLock(
                sessionId,
                "conditional append",
                true,
                (file, lockHeld) -> conditionalAppendRaw(file, expectedLeafId, batch.toString()));
    }

    @Override
    public void delete(String sessionId) {
        withLock(sessionId, "delete", true, (file, lockHeld) -> {
            ensureNoSymlink(file);
            Files.deleteIfExists(file);
            fsyncDirectoryQuietly();
            return null;
        });
        try {
            Path lockFile = lockFile(sessionId);
            if (!Files.isSymbolicLink(lockFile)) Files.deleteIfExists(lockFile);
        } catch (IOException ignored) {
        }
    }

    @Override
    public Optional<Instant> lastUpdatedAt(String sessionId) {
        return withLock(sessionId, "read updatedAt", false, (file, lockHeld) -> {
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

    private Path lockFile(String sessionId) {
        return directory.resolve(sessionId + ".jsonl.lock");
    }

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

    private void ensureDirectory() throws IOException {
        if (Files.isSymbolicLink(directory)) {
            throw new JiException(JiException.Code.SESSION, "Refusing to use symlink session directory: " + directory);
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS));
            } catch (UnsupportedOperationException e) {
                Files.createDirectories(directory);
            }
        }
    }

    private void createPrivateFile(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS));
        } catch (FileAlreadyExistsException ignored) {
        } catch (UnsupportedOperationException e) {
            try {
                Files.createFile(file);
            } catch (FileAlreadyExistsException ignored) {
            }
        }
    }

    private void ensureFile(Path file) throws IOException {
        ensureNoSymlink(file);
        ensureDirectory();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            createPrivateFile(file);
        }
        ensureNoSymlink(file);
    }

    private void appendRaw(Path file, String payload) throws IOException {
        boolean existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        ensureFile(file);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = openChannelNoFollow(
                file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = ch.size();
            ch.position(size);
            if (size > 0) {
                ByteBuffer last = ByteBuffer.allocate(1);
                if (ch.read(last, size - 1) == 1 && last.get(0) != '\n') {
                    writeAll(ch, new byte[] {'\n'});
                }
            }
            writeAll(ch, bytes);
            if (fsync) ch.force(true);
        }
        if (!existed) fsyncDirectoryQuietly();
    }

    private boolean conditionalAppendRaw(Path file, String expectedLeafId, String payload) throws IOException {
        ensureNoSymlink(file);
        if (expectedLeafId != null && !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        boolean existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        ensureFile(file);
        try (FileChannel ch = openChannelNoFollow(
                file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            if (!matchesTailLocked(ch, expectedLeafId)) return false;
            ch.position(ch.size());
            writeAll(ch, payload.getBytes(StandardCharsets.UTF_8));
            if (fsync) ch.force(true);
        }
        if (!existed) fsyncDirectoryQuietly();
        return true;
    }

    private void fsyncDirectoryQuietly() {
        if (!fsync) return;
        try (FileChannel dirCh = FileChannel.open(directory, StandardOpenOption.READ)) {
            dirCh.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is unsupported on some platforms (e.g. Windows).
        }
    }

    private static boolean matchesTailLocked(FileChannel ch, String expectedLeafId) throws IOException {
        String lastLine = readLastNonBlankLine(ch);
        if (lastLine == null) return expectedLeafId == null;
        SessionEntry tail;
        try {
            tail = SessionEntry.fromJson(lastLine);
        } catch (JiException e) {
            return false;
        }
        if (tail instanceof SessionEntry.Unknown u && SessionHeader.TYPE.equals(u.rawType())) {
            return expectedLeafId == null;
        }
        return expectedLeafId != null && expectedLeafId.equals(tail.id());
    }

    private static String readLastNonBlankLine(FileChannel ch) throws IOException {
        long size = ch.size();
        if (size <= 0) return null;
        long end = size;
        int window = TAIL_READ_INITIAL;
        while (end > 0) {
            long start = Math.max(0, end - window);
            int len = Math.toIntExact(end - start);
            byte[] buf = readRange(ch, start, len);
            int right = buf.length - 1;
            while (right >= 0 && isLineWhitespace(buf[right])) right--;
            if (right < 0) {
                end = start;
                continue;
            }
            int left = right;
            while (left >= 0 && buf[left] != '\n') left--;
            if (left >= 0 || start == 0) {
                int lineStart = left + 1;
                return new String(buf, lineStart, right - lineStart + 1, StandardCharsets.UTF_8).strip();
            }
            end = start + right + 1;
            window = Math.min(Integer.MAX_VALUE / 2, window * 2);
        }
        return null;
    }

    private static byte[] readRange(FileChannel ch, long start, int len) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(len);
        long pos = start;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos);
            if (n < 0) break;
            pos += n;
        }
        return buf.position() == len ? buf.array() : Arrays.copyOf(buf.array(), buf.position());
    }

    private static boolean isLineWhitespace(byte b) {
        return b == '\n' || b == '\r' || b == ' ' || b == '\t';
    }

    private static void writeAll(FileChannel ch, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) ch.write(buf);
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

    private void truncateTrailingCorruptLine(Path file, String sessionId, long lastGoodOffset) {
        // Re-acquire exclusive lock on the dedicated .lock file and re-verify the tail from lastGoodOffset
        // so we never truncate valid entries appended by another process between read and heal.
        try {
            Path lf = lockFile(sessionId);
            ensureDirectory();
            ensureNoSymlink(lf);
            createPrivateFile(lf);
            try (FileChannel lockCh = openChannelNoFollow(lf, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = lockCh.lock();
                    FileChannel ch = openChannelNoFollow(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                long size = ch.size();
                if (size <= lastGoodOffset) return;
                LineReader reader = new LineReader(ch, lastGoodOffset);
                LineSlice firstAfter = reader.nextNonBlank();
                if (firstAfter == null) {
                    ch.truncate(lastGoodOffset);
                    if (fsync) ch.force(true);
                    return;
                }
                if (reader.nextNonBlank() != null) {
                    // Another writer appended more lines after the observed corrupt tail; do not truncate blindly.
                    return;
                }
                try {
                    SessionEntry.fromJson(firstAfter.text());
                    return;
                } catch (JiException stillCorrupt) {
                    ch.truncate(lastGoodOffset);
                    if (fsync) ch.force(true);
                }
            }
        } catch (OverlappingFileLockException | IOException ignored) {
        }
    }

    private record LineSlice(String text, long endOffset) {}

    private static final class LineReader {
        private final FileChannel ch;
        private final ByteBuffer buf = ByteBuffer.allocate(8192);
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(512);
        private long pos = 0;

        LineReader(FileChannel ch) {
            this(ch, 0L);
        }

        LineReader(FileChannel ch, long startPos) {
            this.ch = ch;
            this.pos = startPos;
            this.buf.limit(0);
        }

        LineSlice nextNonBlank() throws IOException {
            while (true) {
                line.reset();
                boolean sawAny = false;
                while (true) {
                    if (!buf.hasRemaining()) {
                        buf.clear();
                        int n = ch.read(buf, pos);
                        if (n <= 0) {
                            buf.limit(0);
                            if (!sawAny) return null;
                            break;
                        }
                        pos += n;
                        buf.flip();
                    }
                    sawAny = true;
                    byte b = buf.get();
                    if (b == '\n') break;
                    line.write(b);
                }
                long endOffset = pos - buf.remaining();
                String text = line.toString(StandardCharsets.UTF_8);
                if (!text.isBlank()) return new LineSlice(text, endOffset);
            }
        }
    }

    @FunctionalInterface
    private interface IoOp<R> {
        R run(Path file, boolean lockHeld) throws IOException;
    }

    private <R> R withLock(String sessionId, String action, boolean exclusive, IoOp<R> op) {
        validateIdentifier(sessionId, "sessionId");
        Path file = directory.resolve(sessionId + ".jsonl");
        Path lf = lockFile(sessionId);
        ReentrantLock lock = LOCK_STRIPES_ARRAY[(file.toString().hashCode() & Integer.MAX_VALUE) % LOCK_STRIPES];
        lock.lock();
        try {
            if (!exclusive && !Files.exists(lf, LinkOption.NOFOLLOW_LINKS)) {
                return op.run(file, false);
            }
            if (exclusive) {
                ensureDirectory();
                ensureNoSymlink(lf);
                createPrivateFile(lf);
            } else {
                ensureNoSymlink(lf);
            }
            try (FileChannel lockCh = exclusive
                            ? openChannelNoFollow(lf, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                            : openChannelNoFollow(lf, StandardOpenOption.READ);
                    FileLock ignored = exclusive ? lockCh.lock() : lockCh.lock(0L, Long.MAX_VALUE, true)) {
                return op.run(file, true);
            }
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
