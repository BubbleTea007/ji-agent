package io.github.bubbletea007.ji.ai;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.sun.net.httpserver.HttpServer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.notContaining;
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
    void openAiChatCompletionsStreamsReasoningReplayHttpInterceptorAndMultimodalToolResult() {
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
        HttpInterceptor interceptor = HttpInterceptor.beforeRequest(call -> call.withBody("custom_flag", true))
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

        ChatModel model = Models.compatible("deepseek", wireMock.baseUrl() + "/v1", "deepseek-v4-pro")
                .reasoning(true)
                .extraBody("thinking", Map.of("type", "enabled"))
                .interceptor(interceptor)
                .build();

        ToolDefinition weather = ToolDefinition.of(
                "weather",
                "Get weather",
                Schema.object().required("city", Schema.string("City")).build());
        List<Message> msgs = List.of(
                Message.user("Read logo"),
                new Message.Assistant(
                        List.of(
                                new Content.Thinking("prior reasoning", "reasoning_content", false),
                                new Content.Thinking("foreign thinking", "anthropic-sig", false),
                                Content.toolCall("c0", "read", Map.of("path", "logo.png"))),
                        "deepseek",
                        "deepseek-v4-pro",
                        Usage.ZERO,
                        StopReason.TOOL_USE,
                        null),
                Message.toolResult("c0", "read", List.of(Content.image("YWJj", "image/png")), false));
        Message.Assistant result = model.chat(
                Prompt.of("Be helpful", msgs, List.of(weather)),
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
                .withRequestBody(containing("\"reasoning_content\":\"prior reasoning\""))
                .withRequestBody(notContaining("foreign thinking"))
                .withRequestBody(containing("data:image/png;base64,YWJj")));

        // Verify Chat Completions seals index 0 early, as soon as index 1 begins streaming
        List<String> streamTimeline = new ArrayList<>();
        AssistantStream ccStream = new AssistantStream("deepseek-v4-pro", ev -> {
            if (ev instanceof AssistantEvent.ToolCallEnd(var tc)) streamTimeline.add("end:" + tc.name());
            else if (ev instanceof AssistantEvent.ToolCallDelta d) streamTimeline.add("delta:" + d.name());
        });
        var ccProto = new OpenAiChatProtocol(ModelInfo.of("deepseek", "deepseek-v4-pro"));
        ccProto.onSseEvent(
                ccStream,
                null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"read_a\",\"arguments\":\"{\\\"k\\\":\\\"1\\\"}\"}}]}}]}");
        ccProto.onSseEvent(
                ccStream,
                null,
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"c2\",\"function\":{\"name\":\"read_b\",\"arguments\":\"{\\\"k\\\":\\\"2\\\"}\"}}]}}]}");
        assertThat(streamTimeline).containsExactly("delta:read_a", "end:read_a", "delta:read_b");
        ccStream.markDone();
        assertThat(ccStream.finish("deepseek").toolCalls())
                .extracting(Content.ToolCall::name)
                .containsExactly("read_a", "read_b");

        // Premature SSE EOF without completion signal must fail as retryable provider error
        AssistantStream truncatedStream = new AssistantStream("deepseek-v4-pro", null);
        truncatedStream.text("halfway...");
        assertThatThrownBy(() -> truncatedStream.finish("deepseek")).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.PROVIDER);
            assertThat(e.retryable()).isTrue();
        });

        // Malformed tool-call JSON on non-LENGTH completion must fail with INVALID_JSON instead of {}
        AssistantStream malformedTool = new AssistantStream("deepseek-v4-pro", null);
        malformedTool.openTool(0, "c_bad", "read");
        malformedTool.toolDelta(0, "{\"path\": \"unterminated");
        malformedTool.stopStatus("tool_calls");
        assertThatThrownBy(() -> malformedTool.finish("deepseek"))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_JSON));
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

        ChatModel model = Models.openai("gpt-6.2-sol")
                .baseUrl(wireMock.baseUrl() + "/v1")
                .apiKey("test-key")
                .headers(Map.of("x-tenant", "acme"))
                .apiMode(Models.ApiMode.RESPONSES)
                .build();

        Message.Assistant reply = model.complete(
                Prompt.of("sys", List.of(Message.user("ping"))),
                ChatOptions.builder().thinkingLevel(ThinkingLevel.MEDIUM).build(),
                CancellationToken.none());
        assertThat(reply.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(reply.toolCalls()).singleElement().satisfies(tc -> {
            assertThat(tc.id()).isEqualTo("call_r1");
            assertThat(tc.arguments()).containsEntry("host", "a");
        });
        wireMock.verify(postRequestedFor(urlEqualTo("/v1/responses"))
                .withHeader("x-tenant", equalTo("acme"))
                .withRequestBody(containing("\"role\":\"developer\""))
                .withRequestBody(containing("\"effort\":\"medium\"")));

        // Verify Responses API response.failed classifies retryable vs non-retryable errors accurately
        wireMock.stubFor(
                post(urlEqualTo("/v1/responses"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "event: response.failed\ndata: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"invalid_request_error\",\"message\":\"bad schema\"}}}\n\n")));
        assertThatThrownBy(() -> model.complete(Prompt.of("hi"))).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.PROVIDER);
            assertThat(e.retryable()).isFalse();
            assertThat(e.getMessage()).contains("bad schema");
        });

        wireMock.stubFor(
                post(urlEqualTo("/v1/responses"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "event: error\ndata: {\"type\":\"error\",\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"slow down\"}}\n\n")));
        assertThatThrownBy(() -> model.complete(Prompt.of("hi"))).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.PROVIDER);
            assertThat(e.retryable()).isTrue();
            assertThat(e.getMessage()).contains("slow down");
        });

        // Also support official flat OpenAI Responses SSE error payloads
        wireMock.stubFor(
                post(urlEqualTo("/v1/responses"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "event: error\ndata: {\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"flat slow down\"}\n\n")));
        assertThatThrownBy(() -> model.complete(Prompt.of("hi"))).isInstanceOfSatisfying(JiException.class, e -> {
            assertThat(e.code()).isEqualTo(JiException.Code.PROVIDER);
            assertThat(e.retryable()).isTrue();
            assertThat(e.getMessage()).contains("flat slow down");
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
                Prompt.of("sys", List.of(Message.user("judge"))),
                ChatOptions.builder()
                        .thinkingLevel(ThinkingLevel.OFF)
                        .temperature(0.2)
                        .responseFormat(TypeToken.of(Summary.class).jsonSchema())
                        .build(),
                CancellationToken.none());

        Content.Thinking th = (Content.Thinking) reply.content().getFirst();
        assertThat(th.signature()).isEqualTo("sig_part2");
        assertThat(TypeToken.of(Summary.class).parse(reply)).isEqualTo(new Summary("OK", 99));
        wireMock.verify(postRequestedFor(urlPathEqualTo("/v1/messages"))
                .withRequestBody(containing("\"temperature\":0.2"))
                .withRequestBody(containing("\"output_config\""))
                .withRequestBody(containing("\"cache_control\":{\"type\":\"ephemeral\"}")));

        // Canonical JSON key ordering + sliding user cache breakpoints (<= 4 total) + Usage.cacheHitRate()
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("z", 1);
        a.put("a", 2);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("a", 2);
        b.put("z", 1);
        assertThat(JsonCodec.writeCanonical(a)).isEqualTo("{\"a\":2,\"z\":1}").isEqualTo(JsonCodec.writeCanonical(b));
        assertThat(new Usage(20, 10, 80, 0, 0, 110).cacheHitRate()).isEqualTo(0.8);
        assertThat(Usage.ZERO.cacheHitRate()).isEqualTo(0.0);

        List<Message> multiTurn = List.of(Message.user("turn 1"), Message.assistant("reply 1"), Message.user("turn 2"));
        ToolDefinition ping = ToolDefinition.of("ping", "Ping", Schema.emptyObject());
        ModelInfo claudeInfo = new ModelInfo("anthropic", "claude-sonnet-5-5", 200_000, true);
        Map<String, Object> antBody = new AnthropicProtocol(claudeInfo)
                .buildBody(new ChatModel.Request(
                        claudeInfo,
                        Prompt.of("sys", multiTurn, List.of(ping)),
                        ChatOptions.builder()
                                .thinkingLevel(ThinkingLevel.HIGH)
                                .responseFormat(TypeToken.of(Summary.class).jsonSchema())
                                .build(),
                        "s-cache"));
        String antJson = JsonCodec.write(antBody);
        assertThat(antJson)
                .contains("\"cache_control\":{\"type\":\"ephemeral\"}")
                .contains("\"thinking\":{\"type\":\"adaptive\"}")
                .contains("\"effort\":\"high\"")
                .contains("\"type\":\"json_schema\"");
        assertThat(antJson.split("\"cache_control\"", -1).length - 1).isEqualTo(1);

        // Top-level cache_control via model-level extraBody overrides default 5m ephemeral cleanly & merges beneath
        // per-request extra
        Map<String, Object> topLevelCache = Map.of("type", "ephemeral", "ttl", "1h");
        wireMock.stubFor(post(urlPathEqualTo("/v1/messages"))
                .withRequestBody(containing("\"ttl\":\"1h\""))
                .withRequestBody(containing("\"service_tier\":\"priority\""))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(sse)));
        ChatModel customAnt = Models.anthropic("claude-sonnet-5-5")
                .baseUrl(wireMock.baseUrl())
                .apiKey("test-ant-key")
                .extraBody("cache_control", topLevelCache)
                .extraBody("service_tier", "standard")
                .build();
        assertThat(customAnt
                        .chat(
                                Prompt.of("hi"),
                                ChatOptions.builder()
                                        .extraBody("service_tier", "priority")
                                        .build(),
                                null)
                        .text())
                .isEqualTo("{\"title\":\"OK\",\"score\":99}");

        // SSE event: error must throw retryable JiException(PROVIDER) for overloaded_error / api_error
        wireMock.stubFor(
                post(urlPathEqualTo("/v1/messages"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"Transient API error\"}}\n\n")));
        assertThatThrownBy(() -> model.complete(Prompt.of("hi"))).isInstanceOfSatisfying(JiException.class, e -> {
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

        // Lossless scalar coercion for common LLM stringified integer/number/boolean arguments
        Schema coerceSchema = Schema.object()
                .required("count", Schema.integer())
                .required("ratio", Schema.number())
                .optional("enabled", Schema.bool())
                .build();
        Map<String, Object> coerced =
                coerceSchema.validateToolArguments("calc", Map.of("count", "42", "ratio", "3.5", "enabled", "true"));
        assertThat(coerced)
                .containsEntry("count", 42L)
                .containsEntry("ratio", 3.5)
                .containsEntry("enabled", true);
        assertThatThrownBy(() -> coerceSchema.validateToolArguments(
                        "calc", Map.of("count", "42.5", "ratio", "3.5", "enabled", "true")))
                .isInstanceOf(JiException.class)
                .hasMessageContaining("expected integer");

        FauxChatModel fenced =
                new FauxChatModel().enqueueText("```json\n{\"title\":\"Outage\",\"priority\":\"HIGH\"}\n```");
        assertThat(fenced.complete(Prompt.of("hi"), Ticket.class))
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
                        .chat(Prompt.of("hi"), ChatOptions.defaults(), e -> {}))
                .isInstanceOf(JiException.class);
        assertThat(midStreamAttempts.get()).isEqualTo(1);
        assertThat(backup.requests()).isEmpty();

        // StopReason wire format consistency ("tool_use")
        assertThat(StopReason.TOOL_USE.json()).isEqualTo("tool_use");
        assertThat(StopReason.from("tool_use")).isEqualTo(StopReason.TOOL_USE);
        assertThat(StopReason.from("TOOL_USE")).isEqualTo(StopReason.TOOL_USE);

        // Models.compatible requires explicit non-blank provider; ModelRegistry fails fast on duplicate keys
        assertThatThrownBy(() -> Models.compatible(" ", "https://example.com/v1", "m"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Models.compatible("p", " ", "m")).isInstanceOf(IllegalArgumentException.class);
        ChatModel dupA = new FauxChatModel(ModelInfo.of("vendor", "shared-id"));
        ChatModel dupB = new FauxChatModel(ModelInfo.of("vendor", "shared-id"));
        assertThatThrownBy(() -> ModelRegistry.of(dupA, dupB))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
        ModelRegistry reg = ModelRegistry.of(dupA).replace(dupB);
        assertThat(reg.find("vendor", "shared-id")).containsSame(dupB);

        // Schema.strictCompatible rejects unsupported Draft 2020-12 keywords
        assertThat(Schema.fromMap(Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("x", Map.of("type", "string", "minLength", 3)),
                                "required",
                                List.of("x"),
                                "additionalProperties",
                                false))
                        .strictCompatible())
                .isFalse();
        assertThat(Schema.fromMap(Map.of("oneOf", List.of(Map.of("type", "string"))))
                        .strictCompatible())
                .isFalse();

        // ChatOptions.extraBody is deeply immutable
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("type", "enabled");
        ChatOptions opts = ChatOptions.builder().extraBody("thinking", nested).build();
        nested.put("type", "mutated");
        assertThat(((Map<?, ?>) opts.extraBody().get("thinking")).get("type")).isEqualTo("enabled");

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
                data: {"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Plan step "}]}}],"modelVersion":"gemini-4-neon"}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Calling tool"},{"functionCall":{"id":"gcall_1","name":"lookup","args":{"city":"HZ"}},"thoughtSignature":"sig-fc-1"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":20,"candidatesTokenCount":12,"thoughtsTokenCount":8,"totalTokenCount":120}}

                """;
        String turn2Sse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"{\\"title\\":\\"HZ\\",\\"score\\":99}"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":140,"candidatesTokenCount":10,"totalTokenCount":150}}

                """;
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse"))
                .inScenario("gemini-loop")
                .whenScenarioStateIs("Started")
                .willSetStateTo("Turn2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(turn1Sse)));
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse"))
                .inScenario("gemini-loop")
                .whenScenarioStateIs("Turn2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(turn2Sse)));

        ChatModel model = Models.gemini("gemini-4-neon")
                .baseUrl(wireMock.baseUrl() + "/v1beta")
                .apiKey("test-gemini-key")
                .build();

        ToolDefinition lookup = ToolDefinition.of(
                "lookup",
                "Lookup city",
                Schema.object().required("city", Schema.string("City")).build());
        Message.Assistant turn1 = model.chat(
                Prompt.of("You are concise", List.of(Message.user("Check HZ")), List.of(lookup)),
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
        assertThat(turn1.usage()).isEqualTo(new Usage(80, 20, 20, 0, 8, 120));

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
                Prompt.of("You are concise", turn2Msgs, List.of(lookup)),
                ChatOptions.builder().thinkingLevel(ThinkingLevel.OFF).build(),
                CancellationToken.none(),
                Summary.class);
        assertThat(parsed).isEqualTo(new Summary("HZ", 99));

        wireMock.verify(
                2,
                postRequestedFor(urlEqualTo("/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse"))
                        .withHeader("x-goog-api-key", equalTo("test-gemini-key")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse"))
                .withRequestBody(containing("\"parametersJsonSchema\""))
                .withRequestBody(containing("\"thinkingLevel\":\"HIGH\"")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v1beta/models/gemini-4-neon:streamGenerateContent?alt=sse"))
                .withRequestBody(containing("\"thoughtSignature\":\"sig-fc-1\""))
                .withRequestBody(containing("\"functionResponse\""))
                .withRequestBody(containing("\"inlineData\""))
                .withRequestBody(containing("\"thinkingLevel\":\"LOW\""))
                .withRequestBody(containing("\"includeThoughts\":false"))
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
        assertThatThrownBy(() -> g25.complete(Prompt.of("hi")))
                .isInstanceOf(JiException.class)
                .satisfies(e -> assertThat(((JiException) e).retryable()).isTrue());
    }

    @Test
    void sseIdleReadTimeoutAbortsStalledStreamWithRetryableTimeout() throws Exception {
        var stallServer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stallServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(5_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) {
                // Expected when client idle watchdog closes the stalled stream
            }
        });
        stallServer.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        stallServer.start();
        try {
            ChatModel stalledModel = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl("http://127.0.0.1:" + stallServer.getAddress().getPort() + "/v1")
                    .apiKey("test-key")
                    .timeouts(Timeouts.defaults().withIdle(java.time.Duration.ofMillis(200)))
                    .build();

            long start = System.nanoTime();
            assertThatThrownBy(() -> stalledModel.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(JiException.class, e -> {
                        assertThat(e.code()).isEqualTo(JiException.Code.TIMEOUT);
                        assertThat(e.retryable()).isTrue();
                        assertThat(e.getMessage()).contains("idle timed out");
                    });
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(elapsedMs).isLessThan(3_000L);
        } finally {
            stallServer.stop(0);
        }
    }

    @Test
    void sseRetriesBeforeFirstDeltaAndHandlesBomCommentsAndSplitUtf8Chunks() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                byte[] err = "{\"error\":{\"message\":\"temporarily unavailable\"}}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, err.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                // UTF-8 BOM + SSE comment keep-alive + CRLF + multi-byte UTF-8 split mid-codepoint across flushes.
                String payload = "\uFEFF: keep-alive\r\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\r\n\r\n"
                        + ": ping\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"世界\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                byte[] raw = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                int split = raw.length / 2;
                out.write(raw, 0, split);
                out.flush();
                out.write(raw, split, raw.length - split);
                out.flush();
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            ChatModel model = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("test-key")
                    .build()
                    .withRetry(2);

            Message.Assistant reply = model.complete(Prompt.of("hi"));
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(reply.text()).isEqualTo("你好世界");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void customHttpClientIsUsedAndRejectsProxyOrRedirectUnsafeConfigurations() throws Exception {
        AtomicInteger executorTasks = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = "data: {\"choices\":[{\"delta\":{\"content\":\"custom-ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            HttpClient custom = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .executor(command -> {
                        executorTasks.incrementAndGet();
                        command.run();
                    })
                    .build();
            ChatModel model = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("test-key")
                    .httpClient(custom)
                    .build();
            assertThat(model.complete(Prompt.of("hi")).text()).isEqualTo("custom-ok");
            assertThat(executorTasks.get()).isGreaterThan(0);

            assertThatThrownBy(() -> Models.openai("gpt-5-mini")
                            .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                            .httpClient(custom)
                            .httpProxy("http://127.0.0.1:9")
                            .build())
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
            assertThatThrownBy(() -> Models.openai("gpt-5-mini")
                            .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                            .httpClient(HttpClient.newBuilder()
                                    .followRedirects(HttpClient.Redirect.NORMAL)
                                    .build())
                            .build())
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
            assertThatThrownBy(() -> Models.openai("gpt-5-mini")
                            .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                            .httpClient(HttpClient.newBuilder()
                                    .followRedirects(HttpClient.Redirect.ALWAYS)
                                    .build())
                            .build())
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.INVALID_CONFIG));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void transportEnforcesTtfbNoRedirectsSseFrameCapRetryPolicyMultiFallbackAndBoundedRegex() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow-headers/chat/completions", exchange -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/redirect/chat/completions", exchange -> {
            exchange.getResponseHeaders()
                    .add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/ok");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/huge-frame/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(("data: " + "x".repeat(4096) + "\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            } catch (java.io.IOException ignored) {
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        String host = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ChatModel slowTtfb = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl(host + "/slow-headers")
                    .apiKey("test-key")
                    .timeouts(Timeouts.of(java.time.Duration.ofMillis(150), java.time.Duration.ofSeconds(5), null))
                    .build();
            assertThatThrownBy(() -> slowTtfb.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(JiException.class, e -> {
                        assertThat(e.code()).isEqualTo(JiException.Code.TIMEOUT);
                        assertThat(e.retryable()).isTrue();
                        assertThat(e.getMessage()).contains("TTFB");
                    });

            ChatModel noRedirect = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl(host + "/redirect")
                    .apiKey("test-key")
                    .build();
            assertThatThrownBy(() -> noRedirect.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.getMessage()).contains("HTTP 302"));

            ChatModel capped = Models.openai("gpt-5-mini")
                    .apiMode(Models.ApiMode.CHAT_COMPLETIONS)
                    .baseUrl(host + "/huge-frame")
                    .apiKey("test-key")
                    .maxSseFrameBytes(1024)
                    .build();
            assertThatThrownBy(() -> capped.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.getMessage()).contains("maximum size"));
        } finally {
            server.stop(0);
        }

        RetryPolicy policy = RetryPolicy.of(2)
                .withInitialDelay(java.time.Duration.ofMillis(10))
                .withMaxDelay(java.time.Duration.ofMillis(50))
                .withJitter(0.0)
                .withMaxRetryAfter(java.time.Duration.ofSeconds(5));
        assertThat(policy.computeDelay(1, java.time.Duration.ofSeconds(60))).isEqualTo(java.time.Duration.ofSeconds(5));
        assertThat(policy.computeDelay(1, null)).isEqualTo(java.time.Duration.ofMillis(10));

        ChatModel fail1 = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("p1", "m1");
            }

            @Override
            public Message.Assistant chat(
                    Request r, CancellationToken c, java.util.function.Consumer<AssistantEvent> e) {
                throw new JiException(JiException.Code.PROVIDER, "fail1");
            }
        };
        ChatModel fail2 = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("p2", "m2");
            }

            @Override
            public Message.Assistant chat(
                    Request r, CancellationToken c, java.util.function.Consumer<AssistantEvent> e) {
                throw new JiException(JiException.Code.PROVIDER, "fail2");
            }
        };
        FauxChatModel ok3 = new FauxChatModel(ModelInfo.of("p3", "m3")).enqueueText("recovered-3");
        assertThat(fail1.withFallback(List.of(fail2, ok3))
                        .complete(Prompt.of("hi"))
                        .text())
                .isEqualTo("recovered-3");

        assertThatThrownBy(() -> BoundedRegex.compile("a".repeat(3_000))).isInstanceOf(IllegalArgumentException.class);
        String backrefEvil = "^(a|aa)+\\1$";
        String adversarial = "a".repeat(40) + "!";
        assertThatThrownBy(() -> BoundedRegex.find(
                        BoundedRegex.compile(backrefEvil), adversarial, java.time.Duration.ofMillis(10), null))
                .isInstanceOfSatisfying(
                        JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TIMEOUT));

        // Exhaustive ThinkingLevel mapping, OpenAI refusal/content_filter, and HTTPS-only official host check
        ModelInfo oaiInfo = new ModelInfo("openai", "gpt-6.2-sol", 200_000, true);
        Map<String, Object> oaiMaxBody = new OpenAiResponsesProtocol(oaiInfo)
                .buildBody(new ChatModel.Request(
                        oaiInfo,
                        Prompt.of("hi"),
                        ChatOptions.builder().thinkingLevel(ThinkingLevel.MAX).build()));
        assertThat(oaiMaxBody).containsEntry("reasoning", Map.of("effort", "xhigh"));

        AssistantStream respIncomplete = new AssistantStream("gpt-6.2-sol", null);
        new OpenAiResponsesProtocol(oaiInfo)
                .onSseEvent(
                        respIncomplete,
                        "response.incomplete",
                        "{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"content_filter\"}}}");
        Message.Assistant refused = respIncomplete.finish("openai");
        assertThat(refused.stopReason()).isEqualTo(StopReason.REFUSAL);
        assertThat(refused.errorMessage()).contains("content_filter");

        AssistantStream chatRefusal = new AssistantStream("gpt-6.2-sol", null);
        new OpenAiChatProtocol(oaiInfo)
                .onSseEvent(chatRefusal, null, "{\"choices\":[{\"delta\":{\"refusal\":\"Cannot comply\"}}]}");
        Message.Assistant chatRefused = chatRefusal.finish("openai");
        assertThat(chatRefused.stopReason()).isEqualTo(StopReason.REFUSAL);
        assertThat(chatRefused.errorMessage()).isEqualTo("Cannot comply");

        ModelInfo antInfo = new ModelInfo("anthropic", "claude-sonnet-5-5", 200_000, true);
        Map<String, Object> antXHighBody = new AnthropicProtocol(antInfo)
                .buildBody(new ChatModel.Request(
                        antInfo,
                        Prompt.of("hi"),
                        ChatOptions.builder().thinkingLevel(ThinkingLevel.XHIGH).build()));
        assertThat(antXHighBody).extracting("output_config").isEqualTo(Map.of("effort", "max"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void openAiResponsesRoundTripsEncryptedReasoningAndFiltersForeignThinking() {
        ModelInfo reasoningModel = new ModelInfo("openai", "o4-mini", 200_000, true);
        ModelInfo plainModel = new ModelInfo("openai", "gpt-4o-mini", 128_000, false);
        OpenAiResponsesProtocol protocol = new OpenAiResponsesProtocol(reasoningModel);

        // 1. include=["reasoning.encrypted_content"] added only when reasoning is enabled or model is reasoning & not
        // OFF
        Map<String, Object> defaultBody =
                protocol.buildBody(new ChatModel.Request(reasoningModel, Prompt.of("hi"), ChatOptions.defaults()));
        assertThat(defaultBody).containsEntry("include", List.of("reasoning.encrypted_content"));
        Map<String, Object> offBody = protocol.buildBody(new ChatModel.Request(
                reasoningModel,
                Prompt.of("hi"),
                ChatOptions.builder().thinkingLevel(ThinkingLevel.OFF).build()));
        assertThat(offBody).doesNotContainKey("include");
        Map<String, Object> plainBody = new OpenAiResponsesProtocol(plainModel)
                .buildBody(new ChatModel.Request(plainModel, Prompt.of("hi"), ChatOptions.defaults()));
        assertThat(plainBody).doesNotContainKey("include");
        Map<String, Object> plainEnabledBody = new OpenAiResponsesProtocol(plainModel)
                .buildBody(new ChatModel.Request(
                        plainModel,
                        Prompt.of("hi"),
                        ChatOptions.builder().thinkingLevel(ThinkingLevel.LOW).build()));
        assertThat(plainEnabledBody).containsEntry("include", List.of("reasoning.encrypted_content"));

        // 2. Capture encrypted_content WITH streamed summary deltas (redacted=false)
        AssistantStream withSummary = new AssistantStream("o4-mini", null);
        protocol.onSseEvent(
                withSummary,
                "response.output_item.added",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[]}}");
        protocol.onSseEvent(
                withSummary,
                "response.reasoning_summary_text.delta",
                "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"plan step\"}");
        protocol.onSseEvent(
                withSummary,
                "response.output_item.done",
                "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"plan step\"}],\"encrypted_content\":\"enc_blob_1\"}}");
        protocol.onSseEvent(
                withSummary,
                "response.output_item.added",
                "{\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"}}");
        protocol.onSseEvent(
                withSummary,
                "response.function_call_arguments.done",
                "{\"type\":\"response.function_call_arguments.done\",\"output_index\":1,\"arguments\":\"{\\\"k\\\":1}\"}");
        protocol.onSseEvent(withSummary, "response.completed", "{\"type\":\"response.completed\",\"response\":{}}");
        Message.Assistant summaryReply = withSummary.finish("openai");
        assertThat(summaryReply.content().getFirst()).isInstanceOfSatisfying(Content.Thinking.class, th -> {
            assertThat(th.thinking()).isEqualTo("plan step");
            assertThat(th.redacted()).isFalse();
            assertThat(th.signature()).contains("\"encrypted_content\":\"enc_blob_1\"");
        });

        // 3. Capture encrypted_content WITHOUT summary deltas (redacted=true)
        AssistantStream noSummary = new AssistantStream("o4-mini", null);
        protocol.onSseEvent(
                noSummary,
                "response.output_item.added",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"rs_2\",\"type\":\"reasoning\",\"summary\":[]}}");
        protocol.onSseEvent(
                noSummary,
                "response.output_item.done",
                "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"rs_2\",\"type\":\"reasoning\",\"summary\":[],\"encrypted_content\":\"enc_blob_2\"}}");
        noSummary.text("Final answer");
        noSummary.stopStatus("completed");
        Message.Assistant redactedReply = noSummary.finish("openai");
        assertThat(redactedReply.content().getFirst()).isInstanceOfSatisfying(Content.Thinking.class, th -> {
            assertThat(th.redacted()).isTrue();
            assertThat(th.signature()).contains("\"encrypted_content\":\"enc_blob_2\"");
        });

        // 4. JsonCodec round-trip + chronological replay + ignores Chat Completions & foreign providers
        Message.Assistant decodedSummary =
                (Message.Assistant) JsonCodec.decodeMessage(JsonCodec.encodeMessage(summaryReply));
        Message.Assistant chatProtocolThinking = new Message.Assistant(
                List.of(new Content.Thinking("chat thought", "reasoning_content", false), Content.text("chat ok")),
                "openai",
                "o4-mini",
                Usage.ZERO,
                StopReason.STOP,
                null);
        Message.Assistant foreignThinking = new Message.Assistant(
                List.of(
                        new Content.Thinking(
                                "other",
                                "{\"type\":\"reasoning\",\"id\":\"rs_x\",\"summary\":[],\"encrypted_content\":\"enc_x\"}",
                                true),
                        Content.text("foreign ok")),
                "anthropic",
                "claude-sonnet-5-5",
                Usage.ZERO,
                StopReason.STOP,
                null);

        Map<String, Object> replayBody = protocol.buildBody(new ChatModel.Request(
                reasoningModel,
                Prompt.of(
                        "sys",
                        List.of(
                                Message.user("q1"),
                                decodedSummary,
                                Message.toolResult("call_1", "lookup", "res", false),
                                redactedReply,
                                chatProtocolThinking,
                                foreignThinking)),
                ChatOptions.defaults()));
        List<Map<String, Object>> input = (List<Map<String, Object>>) replayBody.get("input");
        assertThat(input)
                .extracting(m -> m.get("type") != null ? m.get("type") : m.get("role"))
                .containsExactly(
                        "developer",
                        "user",
                        "reasoning",
                        "function_call",
                        "function_call_output",
                        "reasoning",
                        "assistant",
                        "assistant",
                        "assistant");
        assertThat(input.get(2))
                .containsEntry("type", "reasoning")
                .containsEntry("id", "rs_1")
                .containsEntry("encrypted_content", "enc_blob_1")
                .containsEntry("summary", List.of(Map.of("type", "summary_text", "text", "plan step")));
        assertThat(input.get(5))
                .containsEntry("type", "reasoning")
                .containsEntry("id", "rs_2")
                .containsEntry("encrypted_content", "enc_blob_2")
                .containsEntry("summary", List.of());
    }

    @Test
    @SuppressWarnings("unchecked")
    void openAiResponsesRoundTripsPlaintextReasoningContentForOpenResponsesServers() {
        ModelInfo openModel = new ModelInfo("open-gw", "qwen3-thinking", 128_000, true);
        OpenAiResponsesProtocol protocol = new OpenAiResponsesProtocol(openModel);

        // 1. Plaintext reasoning.content streamed via response.reasoning_text.delta
        AssistantStream streamed = new AssistantStream("qwen3-thinking", null);
        protocol.onSseEvent(
                streamed,
                "response.reasoning_text.delta",
                "{\"type\":\"response.reasoning_text.delta\",\"output_index\":0,\"delta\":\"step 1\"}");
        protocol.onSseEvent(
                streamed,
                "response.output_item.done",
                "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"rs_open_1\",\"type\":\"reasoning\",\"summary\":[],\"content\":[{\"type\":\"reasoning_text\",\"text\":\"step 1\"}]}}");
        streamed.text("done1");
        streamed.stopStatus("completed");
        Message.Assistant streamedReply = streamed.finish("open-gw");
        assertThat(streamedReply.content().getFirst()).isInstanceOfSatisfying(Content.Thinking.class, th -> {
            assertThat(th.thinking()).isEqualTo("step 1");
            assertThat(th.redacted()).isFalse();
            assertThat(th.signature())
                    .contains("\"content\":[{\"type\":\"reasoning_text\",\"text\":\"step 1\"}]")
                    .doesNotContain("encrypted_content");
        });

        // 2. Plaintext reasoning.content delivered ONLY in response.output_item.done
        AssistantStream doneOnly = new AssistantStream("qwen3-thinking", null);
        protocol.onSseEvent(
                doneOnly,
                "response.output_item.done",
                "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"rs_open_2\",\"type\":\"reasoning\",\"summary\":[],\"content\":[{\"type\":\"reasoning_text\",\"text\":\"step 2\"}]}}");
        doneOnly.text("done2");
        doneOnly.stopStatus("completed");
        Message.Assistant doneOnlyReply = doneOnly.finish("open-gw");
        assertThat(doneOnlyReply.content().getFirst()).isInstanceOfSatisfying(Content.Thinking.class, th -> {
            assertThat(th.thinking()).isEqualTo("step 2");
            assertThat(th.redacted()).isFalse();
            assertThat(th.signature())
                    .contains("\"content\":[{\"type\":\"reasoning_text\",\"text\":\"step 2\"}]")
                    .doesNotContain("encrypted_content");
        });

        // 3. Survives JsonCodec round-trip and replays without encrypted_content
        Message.Assistant decoded = (Message.Assistant) JsonCodec.decodeMessage(JsonCodec.encodeMessage(doneOnlyReply));
        Map<String, Object> replayBody = protocol.buildBody(new ChatModel.Request(
                openModel,
                Prompt.of("sys", List.of(Message.user("q"), streamedReply, decoded)),
                ChatOptions.defaults()));
        List<Map<String, Object>> input = (List<Map<String, Object>>) replayBody.get("input");
        assertThat(input)
                .extracting(m -> m.get("type") != null ? m.get("type") : m.get("role"))
                .containsExactly("developer", "user", "reasoning", "assistant", "reasoning", "assistant");
        assertThat(input.get(2))
                .containsEntry("type", "reasoning")
                .containsEntry("id", "rs_open_1")
                .containsEntry("summary", List.of())
                .containsEntry("content", List.of(Map.of("type", "reasoning_text", "text", "step 1")))
                .doesNotContainKey("encrypted_content");
        assertThat(input.get(4))
                .containsEntry("type", "reasoning")
                .containsEntry("id", "rs_open_2")
                .containsEntry("summary", List.of())
                .containsEntry("content", List.of(Map.of("type", "reasoning_text", "text", "step 2")))
                .doesNotContainKey("encrypted_content");
    }

    private record StalledServer(HttpServer server, ExecutorService executor) implements AutoCloseable {
        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static StalledServer stalledErrorServer(
            int status, String partialBody, CountDownLatch entered, CountDownLatch release) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, 1024);
                exchange.getResponseBody().write(partialBody.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                entered.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            } finally {
                exchange.close();
            }
        });
        server.start();
        return new StalledServer(server, executor);
    }

    @Test
    void nonSuccessErrorBodyIsBoundedByTheStreamWatchdog() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StalledServer stalled = stalledErrorServer(500, "{\"error\":{\"message\":\"stalled\"}", entered, release);
        try {
            ChatModel model = Models.compatible("local", stalled.baseUrl(), "m")
                    .apiKey("k")
                    .timeouts(Timeouts.of(Duration.ofSeconds(2), Duration.ofMillis(200), null))
                    .build();
            long started = System.nanoTime();
            assertThatThrownBy(() -> model.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TIMEOUT));
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        } finally {
            release.countDown();
            stalled.close();
        }
    }

    @Test
    void totalBudgetCoversNonSuccessErrorBodyRead() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StalledServer stalled = stalledErrorServer(429, "{\"error\":", entered, release);
        try {
            ChatModel model = Models.compatible("local", stalled.baseUrl(), "m")
                    .apiKey("k")
                    .timeouts(Timeouts.of(null, null, Duration.ofMillis(300)))
                    .build();
            long started = System.nanoTime();
            assertThatThrownBy(() -> model.complete(Prompt.of("hi")))
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        } finally {
            release.countDown();
            stalled.close();
        }
    }

    @Test
    void cancellationAbortsDuringNonSuccessErrorBodyRead() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StalledServer stalled = stalledErrorServer(503, "{\"error\":", entered, release);
        try {
            ChatModel model = Models.compatible("local", stalled.baseUrl(), "m")
                    .apiKey("k")
                    .timeouts(Timeouts.of(Duration.ofSeconds(5), Duration.ofSeconds(5), null))
                    .build();
            CancellationToken token = new CancellationToken();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = Thread.ofVirtual().start(() -> {
                try {
                    model.chat(Prompt.of("hi"), ChatOptions.defaults(), token, null);
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            token.cancel();
            worker.join(Duration.ofSeconds(5));
            assertThat(worker.isAlive()).isFalse();
            assertThat(failure.get())
                    .isInstanceOfSatisfying(
                            JiException.class, e -> assertThat(e.code()).isEqualTo(JiException.Code.ABORTED));
        } finally {
            release.countDown();
            stalled.close();
        }
    }

    @Test
    void fallbackNormalizesNullCancellationToken() {
        AtomicReference<CancellationToken> received = new AtomicReference<>();
        ChatModel failing = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("p1", "m1");
            }

            @Override
            public Message.Assistant chat(Request r, CancellationToken c, Consumer<AssistantEvent> e) {
                throw new JiException(JiException.Code.PROVIDER, "fail");
            }
        };
        ChatModel backup = new ChatModel() {
            @Override
            public ModelInfo info() {
                return ModelInfo.of("p2", "m2");
            }

            @Override
            public Message.Assistant chat(Request r, CancellationToken c, Consumer<AssistantEvent> e) {
                received.set(c);
                return Message.Assistant.of("ok");
            }
        };
        assertThat(failing.withFallback(backup)
                        .chat(Prompt.of("hi"), ChatOptions.defaults(), null, null)
                        .text())
                .isEqualTo("ok");
        assertThat(received.get()).isNotNull();
        assertThat(received.get().isCancelled()).isFalse();
    }
}
