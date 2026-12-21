package io.github.bubbletea007.ji.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;

/** Package-private shared JSONL cassette I/O and canonical SHA-256 fingerprinting for {@code ji-eval}. */
final class CassetteIo {
    private CassetteIo() {}

    static boolean hasContent(Path cassette) {
        try {
            return Files.isRegularFile(cassette) && Files.size(cassette) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    static <T> List<T> load(Path cassette, Function<Map<String, Object>, T> decoder) {
        if (!Files.isRegularFile(cassette)) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Cassette file not found: " + cassette);
        }
        try {
            List<String> lines = Files.readAllLines(cassette, StandardCharsets.UTF_8);
            List<T> out = new ArrayList<>();
            for (String line : lines) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) out.add(decoder.apply(JsonCodec.readMap(trimmed)));
            }
            return List.copyOf(out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading cassette " + cassette, e);
        }
    }

    static String fingerprint(Object canonicalPayload) {
        String json = JsonCodec.writeCanonical(canonicalPayload);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static final class Appender {
        private final Path cassette;
        private final ReentrantLock lock = new ReentrantLock();
        private boolean initialized;

        Appender(Path cassette) {
            this.cassette = cassette;
        }

        void append(Map<String, Object> encoded) {
            lock.lock();
            try {
                if (!initialized) {
                    Path parent = cassette.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.writeString(
                            cassette,
                            "",
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING);
                    initialized = true;
                }
                Files.writeString(
                        cassette,
                        JsonCodec.write(encoded) + "\n",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed writing cassette " + cassette, e);
            } finally {
                lock.unlock();
            }
        }
    }
}
