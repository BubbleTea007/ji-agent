package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.ToIntFunction;

import io.github.bubbletea007.ji.ai.JiException;

/**
 * Package-private shared VCR record/replay cassette engine used by both {@link RecordingChatModel}
 * and {@link RecordingTools}, supporting request-fingerprinted ({@code key#occurrence}) and
 * sequential playback modes.
 */
final class VcrEngine<E, V> {
    private final Path cassette;
    private final boolean replay;
    private final boolean sequential;
    private final CassetteIo.Appender appender;
    private final AtomicInteger sequentialCursor;
    private final ConcurrentHashMap<String, AtomicInteger> occurrenceCounters;
    private final List<E> replayEntries;
    private final Map<String, V> replayByKey;
    private final Function<E, V> valueExtractor;
    private final Function<E, Map<String, Object>> encoder;

    VcrEngine(
            Path cassette,
            boolean replay,
            boolean sequential,
            Function<Map<String, Object>, E> decoder,
            Function<E, Map<String, Object>> encoder,
            Function<E, String> keyFn,
            ToIntFunction<E> occFn,
            Function<E, V> valueExtractor) {
        this.cassette = cassette;
        this.replay = replay;
        this.sequential = sequential;
        this.valueExtractor = valueExtractor;
        this.encoder = encoder;
        this.appender = new CassetteIo.Appender(cassette);
        this.sequentialCursor = new AtomicInteger();
        this.occurrenceCounters = new ConcurrentHashMap<>();
        if (replay) {
            this.replayEntries = CassetteIo.load(cassette, decoder);
            Map<String, V> indexed = new LinkedHashMap<>(replayEntries.size());
            for (E e : replayEntries) indexed.put(keyFn.apply(e) + "#" + occFn.applyAsInt(e), valueExtractor.apply(e));
            this.replayByKey = Map.copyOf(indexed);
        } else {
            this.replayEntries = List.of();
            this.replayByKey = Map.of();
        }
    }

    private VcrEngine(
            Path cassette,
            boolean replay,
            boolean sequential,
            CassetteIo.Appender appender,
            AtomicInteger sequentialCursor,
            ConcurrentHashMap<String, AtomicInteger> occurrenceCounters,
            Function<E, Map<String, Object>> encoder,
            Function<E, V> valueExtractor,
            List<E> replayEntries,
            Map<String, V> replayByKey) {
        this.cassette = cassette;
        this.replay = replay;
        this.sequential = sequential;
        this.appender = appender;
        this.sequentialCursor = sequentialCursor;
        this.occurrenceCounters = occurrenceCounters;
        this.encoder = encoder;
        this.valueExtractor = valueExtractor;
        this.replayEntries = replayEntries;
        this.replayByKey = replayByKey;
    }

    VcrEngine<E, V> reuseReplay(boolean newSequential) {
        return new VcrEngine<>(
                cassette,
                true,
                newSequential,
                appender,
                new AtomicInteger(),
                new ConcurrentHashMap<>(),
                encoder,
                valueExtractor,
                replayEntries,
                replayByKey);
    }

    VcrEngine<E, V> reuseRecord(boolean newSequential) {
        return new VcrEngine<>(
                cassette,
                false,
                newSequential,
                appender,
                sequentialCursor,
                occurrenceCounters,
                encoder,
                valueExtractor,
                replayEntries,
                replayByKey);
    }

    boolean isReplay() {
        return replay;
    }

    boolean isSequential() {
        return sequential;
    }

    List<E> replayEntries() {
        return replayEntries;
    }

    int nextOccurrence(String key) {
        if (sequential) return sequentialCursor.getAndIncrement();
        return occurrenceCounters
                .computeIfAbsent(key, ignored -> new AtomicInteger())
                .getAndIncrement();
    }

    V resolveReplay(String label, String key, int occurrence) {
        if (sequential) {
            if (occurrence >= replayEntries.size()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG,
                        "Cassette exhausted at call #" + (occurrence + 1) + (label != null ? " (" + label + ")" : "")
                                + ": " + cassette);
            }
            return valueExtractor.apply(replayEntries.get(occurrence));
        }
        V hit = replayByKey.get(key + "#" + occurrence);
        if (hit == null) {
            String target =
                    label != null ? "\"" + label + "\" (" + key + "#" + occurrence + ")" : key + "#" + occurrence;
            throw new JiException(
                    JiException.Code.INVALID_CONFIG, "No recorded entry for " + target + " in " + cassette);
        }
        return hit;
    }

    void record(E entry) {
        appender.append(encoder.apply(entry));
    }
}
