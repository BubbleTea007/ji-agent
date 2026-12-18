package io.github.bubbletea007.ji.examples;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.bubbletea007.ji.ai.Description;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentResponse;
import io.github.bubbletea007.ji.core.AgentSession;
import io.github.bubbletea007.ji.core.Approval;
import io.github.bubbletea007.ji.core.Tool;
import io.github.bubbletea007.ji.eval.MockChatModel;
import io.github.bubbletea007.ji.session.SessionEntry;
import io.github.bubbletea007.ji.session.SessionHeader;
import io.github.bubbletea007.ji.session.SessionManager;
import io.github.bubbletea007.ji.session.SessionStore;

/**
 * Zero-API-key runnable demonstration of stateless multi-pod human-in-the-loop approvals
 * ({@link Approval#durable()}) and a custom JSON-serializing {@link SessionStore} backed by
 * {@link SessionHeader#toJson()} and {@link SessionEntry#toJson()}.
 */
public final class DurableApprovalWorkflowExample {
    private DurableApprovalWorkflowExample() {}

    public static final class BillingService {
        private final AtomicInteger refundsExecuted = new AtomicInteger();

        @Tool(value = "Execute a real refund transfer", destructive = true)
        public String refundOrder(
                @Description("Order ID") String orderId, @Description("Amount in USD") int amountUsd) {
            int count = refundsExecuted.incrementAndGet();
            return "Refund #" + count + " executed: $" + amountUsd + " returned for " + orderId;
        }

        public int refundsExecuted() {
            return refundsExecuted.get();
        }
    }

    /**
     * Simulates a database/Redis {@link SessionStore} storing serialized JSON rows (exact pattern
     * used by a JDBC or Redis store in production) with atomic {@code appendIfLeaf} CAS.
     */
    static final class JsonRowDatabaseStore implements SessionStore {
        private final ConcurrentHashMap<String, String> headerJsonBySession = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, List<String>> entryJsonRowsBySession = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> leafIdBySession = new ConcurrentHashMap<>();

        @Override
        public void writeHeader(String sessionId, SessionHeader header) {
            headerJsonBySession.putIfAbsent(sessionId, header.toJson());
        }

        @Override
        public void updateHeader(String sessionId, SessionHeader header) {
            headerJsonBySession.put(sessionId, header.toJson());
        }

        @Override
        public synchronized SessionData loadSession(String sessionId) {
            Optional<SessionHeader> header =
                    Optional.ofNullable(headerJsonBySession.get(sessionId)).map(SessionHeader::fromJson);
            List<SessionEntry> entries = new ArrayList<>();
            for (String json : entryJsonRowsBySession.getOrDefault(sessionId, List.of())) {
                entries.add(SessionEntry.fromJson(json));
            }
            return new SessionData(header, entries);
        }

        @Override
        public List<SessionEntry> load(String sessionId) {
            return loadSession(sessionId).entries();
        }

        @Override
        public void append(String sessionId, SessionEntry entry) {
            appendAll(sessionId, List.of(entry));
        }

        @Override
        public synchronized void appendAll(String sessionId, List<? extends SessionEntry> entries) {
            if (entries.isEmpty()) return;
            List<String> rows = entryJsonRowsBySession.computeIfAbsent(sessionId, ignored -> new ArrayList<>());
            for (SessionEntry entry : entries) {
                rows.add(entry.toJson());
            }
            leafIdBySession.put(sessionId, entries.getLast().id());
        }

        @Override
        public boolean supportsConditionalAppend() {
            return true;
        }

        @Override
        public synchronized boolean appendIfLeaf(
                String sessionId, String expectedLeafId, List<? extends SessionEntry> entries) {
            String currentLeaf = leafIdBySession.get(sessionId);
            if (!Objects.equals(currentLeaf, expectedLeafId)) {
                return false;
            }
            appendAll(sessionId, entries);
            return true;
        }

        @Override
        public synchronized void delete(String sessionId) {
            headerJsonBySession.remove(sessionId);
            entryJsonRowsBySession.remove(sessionId);
            leafIdBySession.remove(sessionId);
        }

        @Override
        public synchronized Set<String> listIds() {
            Set<String> ids = new LinkedHashSet<>(headerJsonBySession.keySet());
            ids.addAll(entryJsonRowsBySession.keySet());
            return Set.copyOf(ids);
        }
    }

    public static void main(String[] args) {
        BillingService billing = new BillingService();
        JsonRowDatabaseStore sharedDbStore = new JsonRowDatabaseStore();

        MockChatModel mock = MockChatModel.create()
                .enqueueToolCall("call_refund_42", "refundOrder", Map.of("orderId", "ORD-42", "amountUsd", 49))
                .enqueueText("Done! Refunded $49 for order ORD-42 after supervisor approval.");

        Agent agent = Agent.builder(mock)
                .systemPrompt("You handle customer refunds.")
                .toolsFrom(billing)
                .interceptor(Approval.durable().forDestructive().build())
                .build();

        String sessionId = "ticket-42";
        String pendingToolCallId;

        // Pod A handles POST /chat -> hits destructive refundOrder -> suspends immediately with 0 parked threads
        try (SessionManager podASessions =
                SessionManager.builder(agent, sharedDbStore).build()) {
            AgentSession s = podASessions.open(sessionId);
            AgentResponse r1 = s.run("Please refund $49 on order ORD-42.");
            if (!r1.isSuspended()) {
                throw new IllegalStateException("Expected destructive tool to suspend for approval");
            }
            AgentSession.PendingExecution pending = s.pendingExecution().orElseThrow();
            AgentSession.PendingToolCall tc = pending.toolCalls().getFirst();
            pendingToolCallId = tc.toolCallId();
            System.out.println("[Pod A] Run suspended cleanly! Pending approval: tool=" + tc.toolName() + ", args="
                    + tc.arguments() + ", refundsExecuted=" + billing.refundsExecuted());
            podASessions.evictIfIdle(sessionId);
        }

        // Hours later, Pod B handles POST /approve -> reloads from shared store -> executes tool & finishes turn
        try (SessionManager podBSessions =
                SessionManager.builder(agent, sharedDbStore).build()) {
            AgentSession resumed = podBSessions.open(sessionId);
            AgentResponse r2 = resumed.resume(new AgentSession.ResumeInput(
                            List.of(), Map.of(pendingToolCallId, Approval.Decision.approved())))
                    .complete();
            System.out.println("[Pod B] Resumed & completed: " + r2.text());
            System.out.println("[Pod B] Refunds executed: " + billing.refundsExecuted());
        }
    }
}
