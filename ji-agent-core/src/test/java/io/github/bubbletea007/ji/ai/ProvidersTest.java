package io.github.bubbletea007.ji.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProvidersTest {
    private WireMockServer wireMock;

    enum Priority {
        LOW,
        HIGH
    }

    @Description("A support ticket")
    record Ticket(@Description("Ticket title") String title, Priority priority, Optional<String> notes) {}

    record TreeNode(String name, Optional<TreeNode> child) {}

    record Summary(String title, int score) {}

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @AfterEach
    void tearDown() {
        wireMock.stop();
    }

    @Test
    void openAiChatCompletionsStreamsDialectProviderHookAndMultimodalToolResult() {
        String sse = """
                data: {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"think "},"finish_reason":null}]}

                data: {"id":"c1","choices":[{"index":0,"delta":{"content":"Checking "},"finish_reason":null}]}

                data: {"id":"c1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"weather","arguments":"{\\"city\\":\\"HZ\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: {"id":"c1","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

                data: [DONE]

                """;
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withHeader("x-request-id", "req-1")
                        .withBody(sse)));

        List<String> lifecycle = new ArrayList<>();
        List<String> rawFrames = new ArrayList<>();
        ProviderHook hook = ProviderHook.mutateBody((body, req) -> body.put("custom_flag", true))
                .andThen((call, next) -> {
                    lifecycle.add("before");
                    try {
                        Message.Assistant reply =
                                next.proceed(call.withHeader("Authorization", "Bearer dynamic-hook-key")
                                        .withHeader("x-trace", "t-1")
                                        .onResponse((st, h) -> lifecycle.add("resp:" + st + ":"
                                                + h.get("x-request-id").getFirst()))
                                        .onSseEvent((ev, data) -> rawFrames.add(data)));
                        lifecycle.add("after");
                        return reply;
                    } finally {
                        lifecycle.add("finally");
                    }
                });

        ChatModel model = Models.compatible(wireMock.baseUrl() + "/v1", "deepseek-reasoner")
                .provider("deepseek")
                .reasoning(true)
                .dialect(Models.Dialect.DEEPSEEK)
                .hook(hook)
                .build();

        ToolDefinition weather = ToolDefinition.of(
                "weather",
                "Get weather",
                Schema.object().required("city", Schema.string("City")).build());
        List<Message> msgs = List.of(
                Message.user("Read logo"),
                new Message.Assistant(
                        List.of(Content.toolCall("c0", "read", Map.of("path", "logo.png"))),
                        "deepseek",
                        "deepseek-reasoner",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null),
                Message.toolResult("c0", "read", List.of(Content.image("YWJj", "image/png")), false));
        Message.Assistant result = model.chat(
                Context.of("Be helpful", msgs, List.of(weather)),
                ChatOptions.builder()
                        .maxTokens(512)
                        .thinkingLevel(ThinkingLevel.HIGH)
                        .build(),
                null);

        assertThat(result.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(result.usage().totalTokens()).isEqualTo(15);
        assertThat(result.thinking()).isEqualTo("think ");
        assertThat(result.text()).isEqualTo("Checking ");
        assertThat(result.toolCalls().getFirst().arguments()).containsEntry("city", "HZ");
        assertThat(lifecycle).containsExactly("before", "resp:200:req-1", "after", "finally");
        assertThat(rawFrames).contains("[DONE]");

        wireMock.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer dynamic-hook-key"))
                .withHeader("x-trace", equalTo("t-1"))
                .withRequestBody(containing("\"custom_flag\":true"))
                .withRequestBody(containing("\"thinking\":{\"type\":\"enabled\"}"))
                .withRequestBody(containing("data:image/png;base64,YWJj")));
    }

    @Test
    void openAiResponsesApiReturnsToolUseStopReasonOnFunctionCall() {
        String sse = """
                event: response.output_item.added
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","call_id":"call_r1","name":"ping"}}

                event: response.function_call_arguments.delta
                data: {"type":"response.function_call_arguments.delta","output_index":0,"delta":"{\\"host\\":\\"a\\"}"}

                event: response.function_call_arguments.done
                data: {"type":"response.function_call_arguments.done","output_index":0,"arguments":"{\\"host\\":\\"a\\"}"}

                event: response.completed
                data: {"type":"response.completed","response":{"model":"gpt-5-mini","usage":{"input_tokens":8,"output_tokens":4,"total_tokens":12}}}

                """;
        wireMock.stubFor(post(urlEqualTo("/v1/responses"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(sse)));

        ChatModel model = Models.openai("gpt-5-mini")
                .baseUrl(wireMock.baseUrl() + "/v1")
                .apiKey("test-key")
                .apiMode(Models.ApiMode.RESPONSES)
                .build();

        Message.Assistant reply = model.complete(Context.of("sys", List.of(Message.user("ping"))));
        assertThat(reply.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(reply.toolCalls()).singleElement().satisfies(tc -> {
            assertThat(tc.id()).isEqualTo("call_r1");
            assertThat(tc.arguments()).containsEntry("host", "a");
        });
    }

    @Test
    void anthropicStreamsMultiChunkSignaturePreservesTemperatureOnOffAndRaisesSseError() {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"model":"claude-sonnet-4-6","usage":{"input_tokens":12,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"step"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig_"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"part2"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"{\\"title\\":\\"OK\\",\\"score\\":99}"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":1}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":20}}

                """;
        wireMock.stubFor(post(urlPathEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(sse)));

        ChatModel model = Models.anthropic("claude-sonnet-4-6")
                .baseUrl(wireMock.baseUrl() + "/v1") // Verifies no /v1/v1/messages bug
                .apiKey("test-ant-key")
                .build();

        Message.Assistant reply = model.complete(
                Context.of("sys", List.of(Message.user("judge"))),
                ChatOptions.builder()
                        .thinkingLevel(ThinkingLevel.OFF)
                        .temperature(0.2)
                        .responseFormat(TypeToken.of(Summary.class).jsonSchema())
                        .build());

        Content.Thinking th = (Content.Thinking) reply.content().getFirst();
        assertThat(th.signature()).isEqualTo("sig_part2");
        assertThat(TypeToken.of(Summary.class).parse(reply)).isEqualTo(new Summary("OK", 99));
        wireMock.verify(postRequestedFor(urlPathEqualTo("/v1/messages"))
                .withRequestBody(containing("\"temperature\":0.2"))
                .withRequestBody(containing("\"output_config\"")));

        // SSE event: error must throw retryable JiException(PROVIDER) for overloaded_error / api_error
        wireMock.stubFor(
                post(urlPathEqualTo("/v1/messages"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"Transient API error\"}}\n\n")));
        assertThatThrownBy(() -> model.complete(Context.of("hi"))).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.PROVIDER);
            assertThat(e.retryable()).isTrue();
            assertThat(e.getMessage()).contains("Transient API error");
        });
    }

    @Test
    void schemaTypeTokenRetryFallbackAndCancellationTokenContractsHold() {
        // Strict-first Schema + recursive record validation + TypeToken markdown fence stripping
        Schema ticketSchema = Schema.fromType(Ticket.class);
        assertThat(ticketSchema.strictCompatible()).isTrue();
        Map<String, Object> withNull = new LinkedHashMap<>();
        withNull.put("title", "Outage");
        withNull.put("priority", "HIGH");
        withNull.put("notes", null);
        assertThat(ticketSchema.validateToolArguments("t", withNull)).containsEntry("title", "Outage");
        assertThat(Schema.fromType(TreeNode.class).validate(Map.of("name", "root", "child", Map.of("name", "leaf"))))
                .isEmpty();

        FauxChatModel fenced =
                new FauxChatModel().enqueueText("```json\n{\"title\":\"Outage\",\"priority\":\"HIGH\"}\n```");
        assertThat(fenced.complete(Context.of("hi"), Ticket.class))
                .isEqualTo(new Ticket("Outage", Priority.HIGH, Optional.empty()));

        // Stream-safe retry & fallback: retry before delta, never retry/fallback after delta emitted
        AtomicInteger midStreamAttempts = new AtomicInteger();
        ChatModel midFail = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("test", "mid");
            }

            @Override
            public Message.Assistant chat(
                    Request req, CancellationToken c, java.util.function.Consumer<AssistantEvent> ev) {
                midStreamAttempts.incrementAndGet();
                if (ev != null) ev.accept(new AssistantEvent.TextDelta("partial"));
                throw JiException.retryable(JiException.Code.PROVIDER, "reset", null, null);
            }
        };
        FauxChatModel backup = new FauxChatModel().enqueueText("unused");
        assertThatThrownBy(() -> midFail.withRetry(3)
                        .withFallback(backup)
                        .chat(Context.of("hi"), ChatOptions.defaults(), e -> {}))
                .isInstanceOf(JiException.class);
        assertThat(midStreamAttempts.get()).isEqualTo(1);
        assertThat(backup.requests()).isEmpty();

        // CancellationToken.none() is shared sentinel; cancel fires listener at most once
        assertThat(CancellationToken.none()).isSameAs(CancellationToken.none());
        CancellationToken tok = new CancellationToken();
        AtomicInteger fired = new AtomicInteger();
        tok.onCancel(fired::incrementAndGet);
        tok.cancel();
        tok.cancel();
        assertThat(fired.get()).isEqualTo(1);
    }

    @Test
    void geminiStreamsThinkingSignaturesToolCallsStructuredOutputsAndRetryableErrors() {
        String turn1Sse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Plan step "}]}}],"modelVersion":"gemini-3-flash"}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Calling tool"},{"functionCall":{"id":"gcall_1","name":"lookup","args":{"city":"HZ"}},"thoughtSignature":"sig-fc-1"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":20,"candidatesTokenCount":12,"thoughtsTokenCount":8,"totalTokenCount":120}}

                """;
        String turn2Sse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"title\\":\\"HZ\\",\\"score\\":99}"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":140,"candidatesTokenCount":10,"totalTokenCount":150}}

                """;
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-3-flash:streamGenerateContent?alt=sse"))
                .inScenario("gemini-loop")
                .whenScenarioStateIs("Started")
                .willSetStateTo("Turn2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(turn1Sse)));
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-3-flash:streamGenerateContent?alt=sse"))
                .inScenario("gemini-loop")
                .whenScenarioStateIs("Turn2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(turn2Sse)));

        ChatModel model = Models.gemini("gemini-3-flash")
                .baseUrl(wireMock.baseUrl() + "/v1beta")
                .apiKey("test-gemini-key")
                .build();

        ToolDefinition lookup = ToolDefinition.of(
                "lookup",
                "Lookup city",
                Schema.object().required("city", Schema.string("City")).build());
        Message.Assistant turn1 = model.chat(
                Context.of("You are concise", List.of(Message.user("Check HZ")), List.of(lookup)),
                ChatOptions.builder()
                        .thinkingLevel(ThinkingLevel.HIGH)
                        .maxTokens(256)
                        .build(),
                null);

        assertThat(turn1.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(turn1.thinking()).contains("Plan step ");
        assertThat(turn1.text()).isEqualTo("Calling tool");
        assertThat(turn1.toolCalls()).singleElement().satisfies(tc -> {
            assertThat(tc.id()).isEqualTo("gcall_1");
            assertThat(tc.name()).isEqualTo("lookup");
            assertThat(tc.arguments()).containsEntry("city", "HZ");
        });
        assertThat(turn1.usage()).isEqualTo(new Usage(80, 12, 20, 0, 8, 120));

        // Turn 2 replays assistant thoughtSignature on functionCall, sends functionResponse + image, and uses
        // responseJsonSchema.
        List<Message> turn2Msgs = List.of(
                Message.user("Check HZ"),
                turn1,
                Message.toolResult(
                        "gcall_1",
                        "lookup",
                        List.of(Content.text("Sunny 25C"), Content.image("aW1n", "image/png")),
                        false));
        Summary parsed = model.complete(
                Context.of("You are concise", turn2Msgs, List.of(lookup)),
                ChatOptions.builder().thinkingLevel(ThinkingLevel.OFF).build(),
                Summary.class);
        assertThat(parsed).isEqualTo(new Summary("HZ", 99));

        wireMock.verify(
                2,
                postRequestedFor(urlEqualTo("/v1beta/models/gemini-3-flash:streamGenerateContent?alt=sse"))
                        .withHeader("x-goog-api-key", equalTo("test-gemini-key")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v1beta/models/gemini-3-flash:streamGenerateContent?alt=sse"))
                .withRequestBody(containing("\"parametersJsonSchema\""))
                .withRequestBody(containing("\"thinkingLevel\":\"HIGH\"")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v1beta/models/gemini-3-flash:streamGenerateContent?alt=sse"))
                .withRequestBody(containing("\"thoughtSignature\":\"sig-fc-1\""))
                .withRequestBody(containing("\"functionResponse\""))
                .withRequestBody(containing("\"inlineData\""))
                .withRequestBody(containing("\"responseMimeType\":\"application/json\""))
                .withRequestBody(containing("\"responseJsonSchema\"")));

        // Inline Gemini SSE RESOURCE_EXHAUSTED error is classified as retryable.
        wireMock.stubFor(
                post(urlEqualTo("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "data: {\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\",\"message\":\"quota\"}}\n\n")));
        ChatModel g25 = Models.gemini("gemini-2.5-flash")
                .baseUrl(wireMock.baseUrl() + "/v1beta")
                .apiKey("k")
                .build();
        assertThatThrownBy(() -> g25.complete(Context.of("hi")))
                .isInstanceOf(JiException.class)
                .satisfies(e -> assertThat(((JiException) e).retryable()).isTrue());
    }
}
