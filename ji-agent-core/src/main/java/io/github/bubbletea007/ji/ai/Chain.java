package io.github.bubbletea007.ji.ai;

import java.util.List;
import java.util.function.Function;

/**
 * Universal around-interceptor invocation chain shared across {@code ji.ai}, {@code ji.core}, and
 * {@code ji.session}.
 */
@FunctionalInterface
public interface Chain<C, R> {

    /** Proceeds to the next interceptor or terminal operation with the (possibly updated) call. */
    R proceed(C call);

    /** Single interceptor step participating in a {@link Chain}. */
    @FunctionalInterface
    interface Step<C, R> {
        R intercept(C call, Chain<C, R> next);
    }

    /** Projection adapting an arbitrary interceptor type {@code I} into a single {@link Chain} stage. */
    @FunctionalInterface
    interface Stage<I, C, R> {
        R intercept(I interceptor, C call, Chain<C, R> next);
    }

    /** Executes {@code steps} in declaration order around {@code terminal}. */
    static <C, R> R execute(List<? extends Step<C, R>> steps, C initial, Function<C, R> terminal) {
        return execute(steps, Step::intercept, initial, terminal);
    }

    /** Executes {@code interceptors} in declaration order around {@code terminal} without intermediate list copies. */
    static <I, C, R> R execute(
            List<? extends I> interceptors, Stage<I, C, R> stage, C initial, Function<C, R> terminal) {
        if (interceptors == null || interceptors.isEmpty()) return terminal.apply(initial);
        return advance(interceptors, stage, 0, initial, terminal);
    }

    private static <I, C, R> R advance(
            List<? extends I> interceptors, Stage<I, C, R> stage, int index, C call, Function<C, R> terminal) {
        if (index >= interceptors.size()) return terminal.apply(call);
        return stage.intercept(
                interceptors.get(index), call, nextCall -> advance(interceptors, stage, index + 1, nextCall, terminal));
    }
}
