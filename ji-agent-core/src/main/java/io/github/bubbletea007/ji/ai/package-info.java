/**
 * Stateless JDK 21 HTTP/2 SSE model providers, wire protocols, domain messages, JSON Schema
 * derivation, cancellation tokens, and typed runtime exceptions.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.ai.Models} — Fluent builders for OpenAI, OpenAI-compatible
 *       vendors (DeepSeek, Qwen, Ollama, vLLM), Anthropic, and Google Gemini.</li>
 *   <li>{@link io.github.bubbletea007.ji.ai.ChatModel} — Stateless streaming/completion contract
 *       with stream-safe {@code withRetry}, {@code withFallback}, and dynamic routing.</li>
 *   <li>{@link io.github.bubbletea007.ji.ai.Message} and {@link io.github.bubbletea007.ji.ai.Content}
 *       — Immutable conversation messages supporting text, reasoning, tool calls, images, and PDFs.</li>
 *   <li>{@link io.github.bubbletea007.ji.ai.CancellationToken} and
 *       {@link io.github.bubbletea007.ji.ai.JiException} — Cooperative cancellation and typed error
 *       codes.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.ai;
