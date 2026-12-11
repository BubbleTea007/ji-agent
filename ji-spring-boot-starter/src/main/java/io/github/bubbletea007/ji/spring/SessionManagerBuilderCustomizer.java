package io.github.bubbletea007.ji.spring;

import io.github.bubbletea007.ji.session.SessionManager;

/**
 * Callback interface implemented by Spring beans to customize the auto-configured
 * {@link SessionManager.Builder} before the {@link SessionManager} is built.
 */
@FunctionalInterface
public interface SessionManagerBuilderCustomizer {
    void customize(SessionManager.Builder builder);
}
