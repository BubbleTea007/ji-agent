package io.github.bubbletea007.ji.core;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ThinkingLevel;

/**
 * Single immutable source of truth for an {@link AgentSession}'s mutable configuration state
 * (active model, thinking level, base system prompt, and optional active tool filter).
 */
public record SessionState(ChatModel model, ThinkingLevel thinkingLevel, String systemPrompt, Set<String> activeTools) {

    /** Serializable, provider-agnostic snapshot persisted in session journals. */
    public record Snapshot(
            String provider,
            String modelId,
            ThinkingLevel thinkingLevel,
            String systemPrompt,
            Set<String> activeTools) {
        public Snapshot {
            activeTools = activeTools == null ? null : Set.copyOf(activeTools);
        }
    }

    public SessionState {
        Objects.requireNonNull(model, "model");
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        activeTools = activeTools == null ? null : Set.copyOf(activeTools);
    }

    public static SessionState fromAgent(Agent agent) {
        Objects.requireNonNull(agent, "agent");
        return new SessionState(agent.model(), agent.options().thinkingLevel(), agent.systemPrompt(), null);
    }

    public Snapshot snapshot() {
        ModelInfo info = model.info();
        return new Snapshot(info.provider(), info.id(), thinkingLevel, systemPrompt, activeTools);
    }

    public SessionState withModel(ChatModel updated) {
        return new SessionState(Objects.requireNonNull(updated, "model"), thinkingLevel, systemPrompt, activeTools);
    }

    public SessionState withThinkingLevel(ThinkingLevel updated) {
        return new SessionState(model, updated, systemPrompt, activeTools);
    }

    public SessionState withSystemPrompt(String updated) {
        return new SessionState(model, thinkingLevel, updated == null ? "" : updated, activeTools);
    }

    public SessionState withActiveTools(Collection<String> updated) {
        return new SessionState(model, thinkingLevel, systemPrompt, updated == null ? null : Set.copyOf(updated));
    }
}
