/**
 * Sandboxed ES2024 programmatic tool orchestration ({@code CodeMode}) powered by GraalJS Community
 * and Java 21 Virtual Threads.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.codemode.CodeMode} — Wraps registered tools as deferred
 *       TypeScript declarations so the model can batch, join, and filter results inside one script
 *       via {@code Promise.all}.</li>
 *   <li>{@link io.github.bubbletea007.ji.codemode.CodeSandbox} — Reusable locked-down JS engine with
 *       no host I/O, network, or reflection access and configurable statement/timeout/tool-call
 *       quotas.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.codemode;
