/**
 * Linear append-only conversation persistence, non-destructive prefix {@code fork()}, idle session
 * eviction, and zero-reflection JSON serialization SPI.
 *
 * <h2>Primary Entry Points</h2>
 * <ul>
 *   <li>{@link io.github.bubbletea007.ji.session.SessionManager} — Thread-safe lifecycle manager
 *       opening, caching, forking, compacting, and evicting persistent sessions.</li>
 *   <li>{@link io.github.bubbletea007.ji.session.SessionStore} — Pluggable persistence SPI (implement
 *       with PostgreSQL, MySQL, or Redis via {@code SessionEntry.toJson()} and
 *       {@code SessionEntry.fromJson(String)}).</li>
 *   <li>{@link io.github.bubbletea007.ji.session.SessionHeader} and
 *       {@link io.github.bubbletea007.ji.session.SessionEntry} — Six-variant append-only journal
 *       records with forward-compatible {@code Unknown} fallback.</li>
 * </ul>
 */
package io.github.bubbletea007.ji.session;
