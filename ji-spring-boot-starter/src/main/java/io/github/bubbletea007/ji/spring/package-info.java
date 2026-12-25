/**
 * Declarative Spring Boot 4 auto-configuration ({@code ji.*}), AOP-proxy-safe {@code @Tool} bean
 * scanning, Fat-JAR {@code Skills} discovery, and actionable startup
 * failure diagnostics.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.spring.JiProperties} — Typed {@code @ConfigurationProperties}
 *       bound under {@code ji.models}, {@code ji.agent}, {@code ji.session}, {@code ji.skills},
 *       {@code ji.workspace}, and {@code ji.mcp}.</li>
 *   <li>{@link io.github.bubbletea007.ji.spring.ModelsBuilderCustomizer},
 *       {@link io.github.bubbletea007.ji.spring.AgentBuilderCustomizer},
 *       {@link io.github.bubbletea007.ji.spring.SessionManagerBuilderCustomizer}, and
 *       {@link io.github.bubbletea007.ji.spring.McpPluginBuilderCustomizer} — Programmatic
 *       customization hooks for auto-configured beans.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.spring;
