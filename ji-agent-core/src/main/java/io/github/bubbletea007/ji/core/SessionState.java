package io.github.bubbletea007.ji.core;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.ai.ThinkingLevel;

/**
 * Single immutable source of truth for an {@link AgentSession}'s mutable configuration state
 * (active model, thinking level, base system prompt, optional active tool filter, and optional
 * active handoff agent key).
 */
public record SessionState(
        ChatModel model,
        ThinkingLevel thinkingLevel,
        String systemPrompt,
        Set<String> activeTools,
        String activeAgent) {

    /** Serializable, provider-agnostic snapshot persisted in session journals. */
    public record Snapshot(
            String provider,
            String modelId,
            ThinkingLevel thinkingLevel,
            String systemPrompt,
            Set<String> activeTools,
            String activeAgent) {
        public Snapshot(
                String provider,
                String modelId,
                ThinkingLevel thinkingLevel,
                String systemPrompt,
                Set<String> activeTools) {
            this(provider, modelId, thinkingLevel, systemPrompt, activeTools, null);
        }

        public Snapshot {
            activeTools = activeTools == null ? null : Set.copyOf(activeTools);
            activeAgent = (activeAgent == null || activeAgent.isBlank()) ? null : activeAgent;
        }
    }

    public SessionState(ChatModel model, ThinkingLevel thinkingLevel, String systemPrompt, Set<String> activeTools) {
        this(model, thinkingLevel, systemPrompt, activeTools, null);
    }

    public SessionState {
        Objects.requireNonNull(model, "model");
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        activeTools = activeTools == null ? null : Set.copyOf(activeTools);
        activeAgent = (activeAgent == null || activeAgent.isBlank()) ? null : activeAgent;
    }

    public static SessionState fromAgent(Agent agent) {
        Objects.requireNonNull(agent, "agent");
        return new SessionState(agent.model(), agent.options().thinkingLevel(), agent.systemPrompt(), null, null);
    }

    public Snapshot snapshot() {
        ModelInfo info = model.info();
        return new Snapshot(info.provider(), info.id(), thinkingLevel, systemPrompt, activeTools, activeAgent);
    }

    public SessionState withModel(ChatModel updated) {
        return new SessionState(
                Objects.requireNonNull(updated, "model"), thinkingLevel, systemPrompt, activeTools, activeAgent);
    }

    public SessionState withThinkingLevel(ThinkingLevel updated) {
        return new SessionState(model, updated, systemPrompt, activeTools, activeAgent);
    }

    public SessionState withSystemPrompt(String updated) {
        return new SessionState(model, thinkingLevel, updated == null ? "" : updated, activeTools, activeAgent);
    }

    public SessionState withActiveTools(Collection<String> updated) {
        return new SessionState(
                model, thinkingLevel, systemPrompt, updated == null ? null : Set.copyOf(updated), activeAgent);
    }

    public SessionState withActiveAgent(String updated) {
        return new SessionState(model, thinkingLevel, systemPrompt, activeTools, updated);
    }
}
