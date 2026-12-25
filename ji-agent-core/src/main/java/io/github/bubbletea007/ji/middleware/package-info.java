/**
 * Built-in production guardrails, context compaction, progressive BM25 tool discovery, and async
 * Virtual-Thread subagents built strictly on public {@code ji.ai} and {@code ji.core} APIs.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Interceptors} — Composable guardrails
 *       ({@code dynamicContext}, {@code parallelGuard}, {@code loopGuard}, {@code softLanding},
 *       {@code offloadToolOutput}, {@code cacheReadOnlyTools}, {@code limitToolConcurrency}).</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Compactor} — CJK-aware, real-{@code Usage}-calibrated
 *       two-stage compaction (ephemeral tool-result pruning plus non-destructive summarization) and
 *       overflow auto-recovery.</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.ToolSearch} and
 *       {@link io.github.bubbletea007.ji.middleware.Bm25Index} — KV-cache-friendly BM25 tool lookup.</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Subagents} — Structured async background
 *       subagents.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.middleware;
