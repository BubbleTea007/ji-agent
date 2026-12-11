package io.github.bubbletea007.ji.core;

import java.util.List;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.TypeToken;

/**
 * Polymorphic prompt and streaming execution surface shared by stateless {@link Agent} blueprints
 * and stateful {@link AgentSession} conversations.
 */
public interface AgentRunner {

    /**
     * Returns a lazy execution handle: no model call is made until {@link AgentStream#complete()} or
     * {@link AgentStream#completeAsync()} is invoked; the handle itself only carries chained options.
     */
    AgentStream stream(List<Message> messages);

    default AgentStream stream(String input) {
        return stream(List.of(Message.user(input)));
    }

    default AgentResponse run(String input) {
        return stream(input).complete();
    }

    default AgentResponse run(List<Message> messages) {
        return stream(messages).complete();
    }

    default <T> AgentResponse.Structured<T> run(String input, Class<T> outputType) {
        return stream(input).complete(outputType);
    }

    default <T> AgentResponse.Structured<T> run(String input, Class<T> outputType, Agent.OutputMode mode) {
        return stream(input).complete(outputType, mode);
    }

    default <T> AgentResponse.Structured<T> run(List<Message> messages, Class<T> outputType) {
        return stream(messages).complete(outputType);
    }

    default <T> AgentResponse.Structured<T> run(String input, TypeToken<T> outputType, Agent.OutputMode mode) {
        return stream(input).complete(outputType, mode);
    }
}
