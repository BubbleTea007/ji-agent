package io.github.bubbletea007.ji.core;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.Usage;

/** Immutable summary of a completed agent run. */
public record AgentResponse(
        Message.Assistant finalMessage,
        List<Message> newMessages,
        List<Message> allMessages,
        Usage usage,
        int turns,
        Duration duration) {

    /** Typed structured-output result paired with the full {@link AgentResponse}. */
    public record Structured<T>(T value, AgentResponse response) {
        public Structured {
            Objects.requireNonNull(response, "response");
        }
    }

    public AgentResponse {
        newMessages = newMessages == null ? List.of() : List.copyOf(newMessages);
        allMessages = allMessages == null ? List.of() : List.copyOf(allMessages);
        usage = usage == null ? Usage.ZERO : usage;
        duration = duration == null ? Duration.ZERO : duration;
    }

    public String text() {
        return finalMessage == null ? "" : finalMessage.text();
    }

    public String thinking() {
        return finalMessage == null ? "" : finalMessage.thinking();
    }

    public StopReason stopReason() {
        return finalMessage == null ? StopReason.STOP : finalMessage.stopReason();
    }

    public boolean isError() {
        return finalMessage != null && finalMessage.isError();
    }

    public Optional<String> errorMessage() {
        return finalMessage == null ? Optional.empty() : Optional.ofNullable(finalMessage.errorMessage());
    }
}
