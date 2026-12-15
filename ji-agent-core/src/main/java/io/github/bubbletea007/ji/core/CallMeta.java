package io.github.bubbletea007.ji.core;

import java.util.function.Consumer;

import io.github.bubbletea007.ji.ai.CancellationToken;

/** Package-private shared invocation metadata carried by all {@link AgentInterceptor} frames. */
record CallMeta(
        String sessionId,
        int turn,
        CancellationToken cancellation,
        RunContext context,
        Consumer<Throwable> errorHandler) {
    CallMeta {
        cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        context = context == null ? new RunContext() : context;
        errorHandler = errorHandler == null ? Agent.NOOP_ERROR_HANDLER : errorHandler;
    }

    void reportError(Throwable error) {
        if (error == null || errorHandler == Agent.NOOP_ERROR_HANDLER) return;
        try {
            errorHandler.accept(error);
        } catch (RuntimeException ignored) {
        }
    }
}
