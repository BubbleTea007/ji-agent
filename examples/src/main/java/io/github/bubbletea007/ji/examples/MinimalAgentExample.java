package io.github.bubbletea007.ji.examples;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.ai.Models;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.Tool;

/**
 * Minimal pure-Java 21 agent example showcasing zero-boilerplate {@code @Tool} binding, fluent
 * streaming, and budget guardrails on an immutable, thread-safe {@link Agent}.
 */
public final class MinimalAgentExample {
    private MinimalAgentExample() {}

    public static final class ClockService {
        @Tool("Return the current timestamp in the requested time zone")
        public String now(
                @Description("Optional IANA time zone id, e.g. Asia/Shanghai (defaults to UTC)")
                        Optional<String> zone) {
            ZoneId zoneId = zone.filter(s -> !s.isBlank()).map(ZoneId::of).orElse(ZoneId.of("UTC"));
            return DateTimeFormatter.ISO_ZONED_DATE_TIME.format(Instant.now().atZone(zoneId));
        }
    }

    public static void main(String[] args) {
        ChatModel model = Models.openai(System.getenv().getOrDefault("JI_MODEL", "gpt-4.1-mini"))
                .build();
        Agent agent = Agent.builder(model)
                .systemPrompt("You are a concise Java assistant.")
                .toolsFrom(new ClockService())
                .runTimeout(Duration.ofSeconds(30))
                .build();

        AgentResponse response = agent.stream("What time is it right now in Asia/Shanghai? Use the now tool.")
                .onText(System.out::print)
                .complete();
        System.out.println(
                "\n[turns=" + response.turns() + ", tokens=" + response.usage().totalTokens() + "]");
    }
}
