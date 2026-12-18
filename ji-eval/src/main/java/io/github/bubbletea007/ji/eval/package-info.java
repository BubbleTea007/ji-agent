/**
 * Zero-extra-dependency unit testing mocks, deterministic VCR JSONL record/replay, production
 * session slicing, and concurrent Virtual-Thread evaluation suites.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.eval.MockChatModel} — Thread-safe scriptable
 *       {@code ChatModel} for fast offline unit tests.</li>
 *   <li>{@link io.github.bubbletea007.ji.eval.Vcr},
 *       {@link io.github.bubbletea007.ji.eval.RecordingChatModel}, and
 *       {@link io.github.bubbletea007.ji.eval.RecordingTools} — SHA-256 fingerprint-matched JSONL
 *       cassette recording and replay.</li>
 *   <li>{@link io.github.bubbletea007.ji.eval.SessionReplay} — Slices exported production JSONL
 *       conversations into zero-side-effect regression cases.</li>
 *   <li>{@link io.github.bubbletea007.ji.eval.Eval} and
 *       {@link io.github.bubbletea007.ji.eval.Grader} — Concurrent evaluation runner and composable
 *       deterministic + LLM-as-a-Judge graders.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.eval;
