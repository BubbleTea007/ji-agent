package io.github.bubbletea007.ji.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a Java method as an {@link AgentTool} discoverable via {@link AgentTools#from(Object)}. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Tool {
    String value() default "";

    String name() default "";

    boolean strict() default true;

    boolean sequential() default false;

    boolean readOnly() default false;

    boolean destructive() default false;

    boolean idempotent() default false;

    boolean openWorld() default false;

    AgentTool.Exposure exposure() default AgentTool.Exposure.DIRECT;

    String[] promptGuidelines() default {};
}
