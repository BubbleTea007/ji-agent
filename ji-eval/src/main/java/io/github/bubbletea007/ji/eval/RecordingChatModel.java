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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.AssistantEvent;
import io.github.bubbletea007.ji.ai.CancellationToken;
import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ToolDefinition;

/**
 * VCR-style JSONL record/replay {@link ChatModel} wrapper enabling zero-cost, millisecond-fast,
 * deterministic CI replay of live LLM interactions.
 */
public final class RecordingChatModel implements ChatModel {

    public enum Mode {
        /** Always calls the delegate and overwrites the cassette file with fresh recordings. */
        RECORD,
        /** Never calls the network; replays exclusively from the cassette file. */
        REPLAY,
        /** Replays when the cassette exists and is non-empty; otherwise records live interactions. */
        AUTO
    }

    public enum MatchMode {
        /** Matches recorded responses by normalized request SHA-256 + occurrence index (concurrency-safe). */
        BY_REQUEST,
        /** Replays recorded responses strictly in file order. */
        SEQUENTIAL
    }

    record CassetteEntry(String key, int occurrence, Message.Assistant reply) {}

    private static final ModelInfo DEFAULT_REPLAY_INFO = new ModelInfo("replay", "cassette", 128_000, true);

    private final ChatModel delegate;
    private final Path cassette;
    private final Mode effectiveMode;
    private final MatchMode matchMode;
    private final ModelInfo info;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicInteger sequentialCursor = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> occurrenceCounters = new ConcurrentHashMap<>();
    private final List<CassetteEntry> replayEntries;
    private final Map<String, Message.Assistant> replayByKey;
    private boolean recordInitialized;

    private RecordingChatModel(ChatModel delegate, Path cassette, Mode requestedMode, MatchMode matchMode) {
        this.cassette =
                Objects.requireNonNull(cassette, "cassette").toAbsolutePath().normalize();
        Objects.requireNonNull(requestedMode, "requestedMode");
        this.matchMode = matchMode == null ? MatchMode.BY_REQUEST : matchMode;
        this.effectiveMode = resolveMode(requestedMode, this.cassette);
        if (this.effectiveMode == Mode.RECORD && delegate == null) {
            throw new IllegalArgumentException(
                    "Delegate ChatModel is required for RECORD/AUTO mode when cassette is absent");
        }
        this.delegate = delegate;
        if (this.effectiveMode == Mode.REPLAY) {
            this.replayEntries = loadCassette(this.cassette);
            Map<String, Message.Assistant> indexed = new LinkedHashMap<>(replayEntries.size());
            for (CassetteEntry e : replayEntries) {
                indexed.put(e.key() + "#" + e.occurrence(), e.reply());
            }
            this.replayByKey = Map.copyOf(indexed);
            this.info = delegate != null ? delegate.info() : inferModelInfo(replayEntries);
        } else {
            this.replayEntries = List.of();
            this.replayByKey = Map.of();
            this.info = delegate.info();
        }
    }

    public static RecordingChatModel record(ChatModel delegate, Path cassette) {
        return new RecordingChatModel(
                Objects.requireNonNull(delegate, "delegate"), cassette, Mode.RECORD, MatchMode.BY_REQUEST);
    }

    public static RecordingChatModel replay(Path cassette) {
        return new RecordingChatModel(null, cassette, Mode.REPLAY, MatchMode.BY_REQUEST);
    }

    public static RecordingChatModel auto(ChatModel delegate, Path cassette) {
        return new RecordingChatModel(delegate, cassette, Mode.AUTO, MatchMode.BY_REQUEST);
    }

    public static RecordingChatModel of(ChatModel delegate, Path cassette, Mode mode, MatchMode matchMode) {
        return new RecordingChatModel(delegate, cassette, mode, matchMode);
    }

    public RecordingChatModel withMatchMode(MatchMode updated) {
        return new RecordingChatModel(delegate, cassette, effectiveMode, updated);
    }

    public Mode effectiveMode() {
        return effectiveMode;
    }

    public Path cassette() {
        return cassette;
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    @Override
    public Message.Assistant chat(Request request, CancellationToken cancellation, Consumer<AssistantEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        if (cancellation != null) cancellation.throwIfCancelled();

        String key = fingerprint(request);
        int occurrence = occurrenceCounters
                .computeIfAbsent(key, ignored -> new AtomicInteger())
                .getAndIncrement();

        if (effectiveMode == Mode.REPLAY) {
            Message.Assistant replayed = resolveReplay(key, occurrence);
            MockChatModel.emitReply(replayed, onEvent);
            return replayed;
        }

        Message.Assistant reply = delegate.chat(request, cancellation, onEvent);
        appendEntry(new CassetteEntry(key, occurrence, reply));
        return reply;
    }

    private Message.Assistant resolveReplay(String key, int occurrence) {
        if (matchMode == MatchMode.SEQUENTIAL) {
            int idx = sequentialCursor.getAndIncrement();
            if (idx >= replayEntries.size()) {
                throw new JiException(
                        JiException.Code.INVALID_CONFIG, "Cassette exhausted at call #" + (idx + 1) + ": " + cassette);
            }
            return replayEntries.get(idx).reply();
        }
        Message.Assistant hit = replayByKey.get(key + "#" + occurrence);
        if (hit == null) {
            throw new JiException(
                    JiException.Code.INVALID_CONFIG,
                    "No recorded reply matching request fingerprint " + key + "#" + occurrence + " in " + cassette);
        }
        return hit;
    }

    private void appendEntry(CassetteEntry entry) {
        ioLock.lock();
        try {
            if (!recordInitialized) {
                Path parent = cassette.getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(
                        cassette,
                        "",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING);
                recordInitialized = true;
            }
            String line = JsonCodec.write(entry) + "\n";
            Files.writeString(
                    cassette, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed writing cassette " + cassette, e);
        } finally {
            ioLock.unlock();
        }
    }

    private static Mode resolveMode(Mode requested, Path cassette) {
        if (requested != Mode.AUTO) return requested;
        try {
            return (Files.isRegularFile(cassette) && Files.size(cassette) > 0) ? Mode.REPLAY : Mode.RECORD;
        } catch (IOException e) {
            return Mode.RECORD;
        }
    }

    private static List<CassetteEntry> loadCassette(Path cassette) {
        if (!Files.isRegularFile(cassette)) {
            throw new JiException(JiException.Code.INVALID_CONFIG, "Cassette file not found: " + cassette);
        }
        try {
            List<String> lines = Files.readAllLines(cassette, StandardCharsets.UTF_8);
            List<CassetteEntry> out = new ArrayList<>();
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                out.add(JsonCodec.read(trimmed, CassetteEntry.class));
            }
            return List.copyOf(out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading cassette " + cassette, e);
        }
    }

    private static ModelInfo inferModelInfo(List<CassetteEntry> entries) {
        for (CassetteEntry e : entries) {
            Message.Assistant r = e.reply();
            if (r != null && !r.provider().isBlank() && !r.model().isBlank()) {
                return ModelInfo.of(r.provider(), r.model());
            }
        }
        return DEFAULT_REPLAY_INFO;
    }

    static String fingerprint(Request request) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("systemPrompt", request.context().effectiveSystemPrompt());
        canonical.put("messages", request.context().messages());
        canonical.put(
                "tools",
                request.context().tools().stream().map(ToolDefinition::name).toList());
        String payload = JsonCodec.write(canonical);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
