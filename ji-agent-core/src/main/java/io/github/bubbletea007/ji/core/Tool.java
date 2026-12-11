package io.github.bubbletea007.ji.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a {@code public} Java method as an {@link AgentTool} discoverable via
 * {@link AgentTools#from(Object)} and Spring auto-configuration.
 *
 * <p>Only {@code public} methods (including methods declared on public interfaces/superclasses
 * behind JDK or CGLIB AOP proxies) are scanned. Tool descriptions may be provided via either
 * {@link #value()} (shorthand) or {@link #description()} (explicit alias).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Tool {
    /** Shorthand description for the model (alias for {@link #description()}). */
    String value() default "";

    /** Explicit description for the model (takes precedence over {@link #value()} when non-blank). */
    String description() default "";

    String name() default "";

    boolean strict() default true;

    /** Per-tool scheduling policy; {@code AUTO} derives sequential execution from {@code destructive}. */
    AgentTool.ToolConcurrency concurrency() default AgentTool.ToolConcurrency.AUTO;

    boolean readOnly() default false;

    boolean destructive() default false;

    boolean idempotent() default false;

    boolean openWorld() default false;

    AgentTool.Exposure exposure() default AgentTool.Exposure.DIRECT;

    String[] promptGuidelines() default {};
}
