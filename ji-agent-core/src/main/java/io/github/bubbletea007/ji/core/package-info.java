/**
 * Core AI Agent execution loop, tool dispatch, human-in-the-loop approvals, multi-turn sessions,
 * trusted per-run context propagation, and peer-to-peer handoffs.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.core.Agent} — Immutable, thread-safe agent blueprint safe
 *       for singleton sharing across concurrent requests.</li>
 *   <li>{@link io.github.bubbletea007.ji.core.AgentSession} — Stateful multi-turn session with live
 *       steering and symmetric durable {@code resume()} / {@code resume(ResumeInput)}.</li>
 *   <li>{@link io.github.bubbletea007.ji.core.Tool} and
 *       {@link io.github.bubbletea007.ji.core.AgentTool} — Declarative and programmatic tool
 *       definitions.</li>
 *   <li>{@link io.github.bubbletea007.ji.core.RunContext} — Thread-safe, per-run business attribute
 *       propagation across Virtual-Thread tool batches and child agents.</li>
 *   <li>{@link io.github.bubbletea007.ji.core.AgentInterceptor} and
 *       {@link io.github.bubbletea007.ji.core.Approval} — Four-stage around-interception and live or
 *       durable human-in-the-loop tool approvals.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.core;
