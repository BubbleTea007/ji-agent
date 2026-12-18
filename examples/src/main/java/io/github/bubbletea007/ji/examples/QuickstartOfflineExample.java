package io.github.bubbletea007.ji.examples;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.RunContext;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.eval.MockChatModel;

/**
 * Zero-API-key 30-second quickstart walking through {@code @Tool} binding, trusted
 * {@link RunContext} identity propagation, streaming callbacks, type-safe structured output, and a
 * multi-turn {@link AgentSession}.
 */
public final class QuickstartOfflineExample {
    public static final RunContext.Key<String> USER_ID = RunContext.Key.of("userId");

    private QuickstartOfflineExample() {}

    public static final class OrderTools {
        @Tool(value = "Look up payment status for an order belonging to the current user", readOnly = true)
        public String lookupOrder(@Description("Order ID, e.g. ORD-42") String orderId, RunContext ctx) {
            String userId = Objects.requireNonNull(ctx.get(USER_ID), "Missing authenticated userId");
            return "Order " + orderId + " (owner=" + userId + "): charged twice ($49.00 x 2), eligible for refund.";
        }
    }

    @Description("Structured refund audit verdict")
    public record RefundAudit(boolean refundRecommended, String orderId, List<String> findings) {}

    public static void main(String[] args) {
        MockChatModel mock = MockChatModel.create()
                // Turn 1..2: tool call + streaming answer
                .enqueueToolCall("call_1", "lookupOrder", Map.of("orderId", "ORD-42"))
                .enqueueText("Order ORD-42 was charged twice ($49.00 x 2). A $49.00 refund is recommended.")
                // Structured output call
                .enqueueStructured(new RefundAudit(true, "ORD-42", List.of("Duplicate $49.00 charge detected")))
                // Multi-turn follow-up
                .enqueueText("The duplicate refund of $49.00 typically settles within 3-5 business days.");

        Agent agent = Agent.builder(mock)
                .systemPrompt("You are a concise order billing assistant.")
                .toolsFrom(new OrderTools())
                .build();

        System.out.println("=== 1. Streaming Tool-Calling Turn (with Trusted RunContext) ===");
        try (AgentSession session = agent.newSession("demo-chat")) {
            AgentResponse turn1 = session.stream("Check order ORD-42 for duplicate charges.")
                    .context(USER_ID, "user_alice")
                    .onToolCall(tc -> System.out.println("[tool] " + tc.name() + " " + tc.arguments()))
                    .onText(System.out::print)
                    .complete();
            System.out.printf(
                    "%n[turns=%d, historySize=%d]%n%n",
                    turn1.turns(), session.messages().size());

            System.out.println("=== 2. Type-Safe Structured Output ===");
            RefundAudit audit = agent.run("Produce a structured audit for ORD-42.", RefundAudit.class)
                    .value();
            System.out.println("Structured verdict: " + audit + "\n");

            System.out.println("=== 3. Multi-Turn Session Follow-Up ===");
            AgentResponse turn2 = session.run("How long will the refund take to arrive?");
            System.out.println(turn2.text());
        }
    }
}
