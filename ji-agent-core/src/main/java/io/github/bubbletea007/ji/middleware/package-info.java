/**
 * Built-in production guardrails, context compaction, progressive tool/skill discovery, and async
 * Virtual-Thread subagents built strictly on public {@code ji.ai} and {@code ji.core} APIs.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Interceptors} — Composable guardrails
 *       ({@code dynamicContext}, {@code parallelGuard}, {@code loopGuard}, {@code softLanding},
 *       {@code offloadToolOutput}, {@code cacheReadOnlyTools}, {@code escalateModel}).</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Compactor} — CJK-aware non-destructive context
 *       summarization and overflow auto-recovery.</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.ToolSearch} and
 *       {@link io.github.bubbletea007.ji.middleware.Skills} — KV-cache-friendly BM25 tool lookup and
 *       {@code agentskills.io} ({@code SKILL.md}) progressive disclosure.</li>
 *   <li>{@link io.github.bubbletea007.ji.middleware.Subagents} and
 *       {@link io.github.bubbletea007.ji.middleware.SignalBus} — Structured async background
 *       subagents and in-memory approval rendezvous.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.middleware;
