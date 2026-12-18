/**
 * Confined workspace filesystem tools, pluggable command execution sandboxing, local skill
 * discovery, and crash-healing JSONL session storage.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.agent.Workspace} — {@code AgentPlugin} bundling confined
 *       {@code StandardTools}, {@code AGENTS.md} / {@code .agents/skills} discovery, and
 *       per-workspace session storage.</li>
 *   <li>{@link io.github.bubbletea007.ji.agent.CommandRunner} and
 *       {@link io.github.bubbletea007.ji.agent.SandboxPolicy} — Fail-closed contract for plugging in
 *       container or MicroVM execution backends.</li>
 *   <li>{@link io.github.bubbletea007.ji.agent.SkillSources} — Filesystem and classpath
 *       {@code SKILL.md} scanners.</li>
 *   <li>{@link io.github.bubbletea007.ji.agent.JsonlSessionStore} — Cross-process locked,
 *       tail-healing local JSONL {@code SessionStore}.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.agent;
