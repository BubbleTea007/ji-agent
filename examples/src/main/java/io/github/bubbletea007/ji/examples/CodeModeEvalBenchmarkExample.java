package io.github.bubbletea007.ji.examples;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.bubbletea007.ji.ai.ChatModel;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.Schema;
import io.github.bubbletea007.ji.codemode.CodeMode;
import io.github.bubbletea007.ji.core.Agent;
import io.github.bubbletea007.ji.core.AgentTool;
import io.github.bubbletea007.ji.core.ToolResult;
import io.github.bubbletea007.ji.eval.Eval;
import io.github.bubbletea007.ji.eval.Grader;
import io.github.bubbletea007.ji.eval.MockChatModel;

/**
 * Zero-API-key offline benchmark powered by {@code ji-eval} comparing:
 * <ol>
 *   <li><b>Classic Multi-Turn Tool Calling</b>: reads 8 simulated 4 KB service logs across 8 sequential
 *       tool calls, pushing every raw log file into LLM prompt context.
 *   <li><b>Code Mode ({@code ji-codemode})</b>: runs 1 sandboxed ES2024 script with concurrent
 *       {@code Promise.all}, filters ERROR entries inside GraalJS, and returns only the 2 matching
 *       incidents to the LLM.
 * </ol>
 */
public final class CodeModeEvalBenchmarkExample {
    private static final int LOG_COUNT = 8;

    private CodeModeEvalBenchmarkExample() {}

    public static void main(String[] args) {
        Map<String, String> logs = buildSimulatedLogs();
        AgentTool<Map<String, Object>> readLog = AgentTool.ofMap(
                        "read_service_log",
                        "Read the full log output of a microservice by name",
                        Schema.object()
                                .required("service", Schema.string("Service name"))
                                .build(),
                        true,
                        (in, ctx) -> {
                            String svc = String.valueOf(in.get("service"));
                            String body = logs.get(svc);
                            return body == null ? ToolResult.error("Unknown service: " + svc) : ToolResult.text(body);
                        })
                .readOnly();

        // 1. Classic multi-turn tool calling: 8 sequential tool turns + 1 final synthesis turn
        MockChatModel classicModel = MockChatModel.create();
        int idx = 1;
        for (String svc : logs.keySet()) {
            classicModel.enqueueToolCall("classic_" + idx++, "read_service_log", Map.of("service", svc));
        }
        classicModel.enqueueText("Incidents found in: payment-service (OOMKilled), auth-service (TLS expired).");
        Agent classicAgent = Agent.builder(classicModel)
                .systemPrompt("Inspect all service logs and list ERROR incidents.")
                .tool(readLog)
                .build();

        // 2. Code Mode: 1 script turn with concurrent Promise.all + in-sandbox filtering + 1 final turn
        String script = """
                const services = [
                    "api-gateway", "order-service", "payment-service", "inventory-service",
                    "auth-service", "notification-service", "billing-service", "search-service"
                ];
                const contents = await Promise.all(
                    services.map(service => tools.read_service_log({ service }))
                );
                const incidents = [];
                for (let i = 0; i < services.length; i++) {
                    const errLines = contents[i].split("\\n").filter(l => l.includes("ERROR"));
                    if (errLines.length > 0) incidents.push({ service: services[i], errors: errLines });
                }
                return incidents;
                """;
        MockChatModel codeModeModel = MockChatModel.create()
                .enqueueToolCall("cm_1", CodeMode.TOOL_NAME, Map.of("code", script))
                .enqueueText("Incidents found in: payment-service (OOMKilled), auth-service (TLS expired).");

        try (CodeMode codeMode = CodeMode.of(readLog)) {
            Agent codeModeAgent = Agent.builder(codeModeModel)
                    .systemPrompt("Inspect all service logs and list ERROR incidents.")
                    .plugin(codeMode)
                    .build();

            Grader expectedIncidents =
                    Grader.allOf(Grader.contains("payment-service"), Grader.contains("auth-service"));

            Eval.Report classicReport = Eval.suite("classic-tool-calling")
                    .target(classicAgent)
                    .addCase(Eval.Case.of("audit-8-services", "Find all ERROR incidents.", expectedIncidents))
                    .run();
            Eval.Report codeModeReport = Eval.suite("codemode-programmatic")
                    .target(codeModeAgent)
                    .addCase(Eval.Case.of("audit-8-services", "Find all ERROR incidents.", expectedIncidents))
                    .run();

            long classicContextChars = sumPromptMessageChars(classicModel.requests());
            long codeModeContextChars = sumPromptMessageChars(codeModeModel.requests());
            double reduction = 100.0 * (1.0 - ((double) codeModeContextChars / Math.max(1L, classicContextChars)));

            System.out.println("=== ji-eval Benchmark: 8-Service Log Audit (4 KB/service) ===");
            System.out.printf(
                    "Classic Multi-Turn : turns=%d, cumulative_context_chars=%d, passed=%s%n",
                    classicReport.results().getFirst().response().turns(),
                    classicContextChars,
                    classicReport.results().getFirst().passed());
            System.out.printf(
                    "CodeMode (GraalJS) : turns=%d, cumulative_context_chars=%d, passed=%s%n",
                    codeModeReport.results().getFirst().response().turns(),
                    codeModeContextChars,
                    codeModeReport.results().getFirst().passed());
            System.out.printf("Context Reduction  : %.1f%%%n", reduction);
        }
    }

    private static Map<String, String> buildSimulatedLogs() {
        List<String> services = List.of(
                "api-gateway",
                "order-service",
                "payment-service",
                "inventory-service",
                "auth-service",
                "notification-service",
                "billing-service",
                "search-service");
        String filler = "2026-12-17T10:00:00Z INFO  request_id=req-99812 latency_ms=12 status=200 ok\n".repeat(52);
        Map<String, String> map = new LinkedHashMap<>(LOG_COUNT);
        for (String svc : services) {
            if ("payment-service".equals(svc)) {
                map.put(svc, filler + "2026-12-17T10:02:14Z ERROR worker OOMKilled while settling batch #44\n");
            } else if ("auth-service".equals(svc)) {
                map.put(svc, filler + "2026-12-17T10:03:09Z ERROR upstream IdP TLS certificate expired\n");
            } else {
                map.put(svc, filler);
            }
        }
        return map;
    }

    private static long sumPromptMessageChars(List<ChatModel.Request> requests) {
        long total = 0;
        for (ChatModel.Request req : requests) {
            for (Message m : req.prompt().messages()) {
                if (m instanceof Message.User u) total += u.text().length();
                else if (m instanceof Message.Assistant a) total += a.text().length();
                else if (m instanceof Message.ToolResult tr) total += tr.text().length();
                else if (m instanceof Message.System s) total += s.text().length();
            }
        }
        return total;
    }
}
