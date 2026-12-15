package io.github.bubbletea007.ji.eval;

import java.nio.file.Path;

import io.github.bubbletea007.ji.ai.ChatModel;

/**
 * Shared VCR record/replay facade and modes used by both {@link RecordingChatModel} and
 * {@link RecordingTools}.
 */
public final class Vcr {
    private Vcr() {}

    /** AUTO model cassette: replay when present, otherwise record through {@code delegate}. */
    public static RecordingChatModel model(ChatModel delegate, Path cassette) {
        return RecordingChatModel.auto(delegate, cassette);
    }

    /** Explicit-mode model cassette. */
    public static RecordingChatModel model(ChatModel delegate, Path cassette, Mode mode) {
        return RecordingChatModel.of(delegate, cassette, mode, MatchMode.BY_REQUEST);
    }

    /** Pure replay model cassette requiring no live delegate. */
    public static RecordingChatModel replayModel(Path cassette) {
        return RecordingChatModel.replay(cassette);
    }

    /** AUTO tool cassette: replay when present, otherwise record live tool results. */
    public static RecordingTools tools(Path cassette) {
        return RecordingTools.auto(cassette);
    }

    /** Explicit-mode tool cassette. */
    public static RecordingTools tools(Path cassette, Mode mode) {
        return RecordingTools.of(cassette, mode, MatchMode.BY_REQUEST);
    }

    public enum Mode {
        /** Always calls the live delegate and overwrites the cassette file with fresh recordings. */
        RECORD,
        /** Never calls the live delegate; replays exclusively from the cassette file. */
        REPLAY,
        /** Replays when the cassette exists and is non-empty; otherwise records live interactions. */
        AUTO
    }

    public enum MatchMode {
        /** Matches recorded entries by normalized request SHA-256 + occurrence index (concurrency-safe). */
        BY_REQUEST,
        /** Replays recorded entries strictly in file order. */
        SEQUENTIAL
    }
}
