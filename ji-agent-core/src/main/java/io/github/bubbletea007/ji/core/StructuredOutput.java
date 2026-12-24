package io.github.bubbletea007.ji.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.bubbletea007.ji.ai.ChatOptions;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.JsonCodec;
import io.github.bubbletea007.ji.ai.StopReason;
import io.github.bubbletea007.ji.ai.TypeToken;
import io.github.bubbletea007.ji.core.Agent.OutputMode;

/**
 * Pure composition layer for typed structured outputs on top of {@link AgentStream}: uses a
 * terminating {@code ji_structured_output} tool when tools are active, or native
 * {@code responseFormat} otherwise, with bounded corrective retries via {@code interceptTurn}.
 */
final class StructuredOutput {
    static final String TOOL_NAME = "ji_structured_output";
    private static final int MAX_RETRIES = 2;

    private StructuredOutput() {}

    static <T> AgentResponse.Structured<T> execute(
            Run.Config base,
            java.util.function.Function<Run.Config, AgentResponse> runner,
            boolean hasAgentTools,
            TypeToken<T> outputType,
            OutputMode requestedMode) {
        boolean hasTools = hasAgentTools || !base.extraTools().isEmpty();
        OutputMode mode = requestedMode == null || requestedMode == OutputMode.AUTO
                ? (hasTools ? OutputMode.FINAL_TOOL : OutputMode.NATIVE)
                : requestedMode;
        ChatOptions.ResponseFormat.JsonSchema format = outputType.jsonSchema();
        AtomicReference<T> captured = new AtomicReference<>();
        AtomicInteger retries = new AtomicInteger();

        ChatOptions options = base.options();
        List<AgentTool<?>> tools = new ArrayList<>(base.extraTools());
        if (mode == OutputMode.FINAL_TOOL) {
            AgentTool<java.util.Map<String, Object>> baseTool = AgentTool.ofMap(
                    TOOL_NAME,
                    "Submit final structured output matching the schema.",
                    format.schema(),
                    format.strict(),
                    (in, ctx) -> {
                        T parsed = outputType.parseMap(in);
                        captured.set(parsed);
                        return ToolResult.terminating(JsonCodec.write(parsed), parsed);
                    });
            tools.add(
                    new AgentTool<java.util.Map<String, Object>>() {
                        @Override
                        public String name() {
                            return baseTool.name();
                        }

                        @Override
                        public String description() {
                            return baseTool.description();
                        }

                        @Override
                        public io.github.bubbletea007.ji.ai.Schema parameters() {
                            return baseTool.parameters();
                        }

                        @Override
                        public boolean strict() {
                            return baseTool.strict();
                        }

                        @Override
                        public boolean isSynthetic() {
                            return true;
                        }

                        @Override
                        public java.util.Map<String, Object> decodeInput(java.util.Map<String, Object> arguments) {
                            return baseTool.decodeInput(arguments);
                        }

                        @Override
                        public ToolResult execute(java.util.Map<String, Object> input, Context context)
                                throws Exception {
                            return baseTool.execute(input, context);
                        }
                    }.readOnly());
        } else {
            options = (options == null ? ChatOptions.defaults() : options)
                    .toBuilder().responseFormat(format).build();
        }

        List<AgentInterceptor> interceptors = new ArrayList<>(base.extraInterceptors());
        interceptors.add(AgentInterceptor.afterTurn((call, outcome) -> {
            if (captured.get() != null) return outcome.end();
            if (outcome.assistant() != null
                    && (outcome.assistant().isError() || outcome.assistant().isRefusal())) {
                return outcome.end();
            }
            if (!outcome.toolResults().isEmpty()) {
                if (mode == OutputMode.FINAL_TOOL) {
                    var failed = outcome.toolResults().stream()
                            .filter(tr -> TOOL_NAME.equals(tr.toolName()) && tr.isError())
                            .findFirst();
                    if (failed.isPresent() && retries.getAndIncrement() >= MAX_RETRIES) {
                        throw new JiException(
                                JiException.Code.INVALID_JSON,
                                "Tool " + TOOL_NAME + " failed schema validation after retries: "
                                        + failed.get().text());
                    }
                }
                return outcome;
            }
            try {
                captured.set(outputType.parse(outcome.assistant()));
                return outcome.end();
            } catch (JiException error) {
                if (retries.getAndIncrement() >= MAX_RETRIES) {
                    throw mode == OutputMode.FINAL_TOOL
                            ? new JiException(
                                    JiException.Code.INVALID_JSON, "Model finished without calling " + TOOL_NAME, error)
                            : error;
                }
                String retry = mode == OutputMode.FINAL_TOOL
                        ? "Deliver your final answer by calling `" + TOOL_NAME + "` with valid arguments."
                        : "Previous output failed JSON schema validation ("
                                + error.getMessage()
                                + "). Return ONLY valid JSON.";
                return outcome.continueWith(retry);
            }
        }));

        Run.Config effective = base.withStructured(options, tools, interceptors);
        AgentResponse response = runner.apply(effective);
        if (response.isSuspended()) {
            throw new JiException(
                    JiException.Code.SESSION, "Structured output run was suspended before producing a value");
        }
        T value = captured.get();
        if (value == null) {
            if (response.stopReason() == StopReason.REFUSAL) {
                throw new JiException(
                        JiException.Code.GUARDRAIL,
                        response.errorMessage().orElse("Model refused structured output request"));
            }
            if (response.isError()) {
                throw new JiException(
                        response.stopReason() == StopReason.ABORTED
                                ? JiException.Code.ABORTED
                                : JiException.Code.PROVIDER,
                        response.errorMessage().orElse("Model failed before producing structured output"));
            }
            value = outputType.parse(response.finalMessage());
        }
        return new AgentResponse.Structured<>(value, response);
    }
}
