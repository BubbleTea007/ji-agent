package io.github.bubbletea007.ji.eval;

/**
 * Shared VCR record/replay modes used by both {@link RecordingChatModel} and
 * {@link RecordingTools}.
 */
public final class Vcr {
    private Vcr() {}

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
