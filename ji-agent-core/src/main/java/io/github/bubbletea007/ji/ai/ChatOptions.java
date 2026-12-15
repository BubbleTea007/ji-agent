package io.github.bubbletea007.ji.ai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable per-request generation options built via {@link #builder()} or {@link #defaults()}. */
public final class ChatOptions {

    public sealed interface ToolChoice
            permits ToolChoice.Auto, ToolChoice.None, ToolChoice.Required, ToolChoice.Specific {
        ToolChoice AUTO = new Auto();
        ToolChoice NONE = new None();
        ToolChoice REQUIRED = new Required();

        record Auto() implements ToolChoice {}

        record None() implements ToolChoice {}

        record Required() implements ToolChoice {}

        record Specific(String name) implements ToolChoice {
            public Specific {
                if (Objects.requireNonNull(name, "name").isBlank()) {
                    throw new IllegalArgumentException("name must not be blank");
                }
            }
        }

        static ToolChoice tool(String name) {
            return new Specific(name);
        }
    }

    public sealed interface ResponseFormat
            permits ResponseFormat.Text, ResponseFormat.JsonObject, ResponseFormat.JsonSchema {
        ResponseFormat TEXT = new Text();
        ResponseFormat JSON_OBJECT = new JsonObject();

        record Text() implements ResponseFormat {}

        record JsonObject() implements ResponseFormat {}

        record JsonSchema(String name, String description, Schema schema, boolean strict) implements ResponseFormat {
            public JsonSchema {
                if (name == null || name.isBlank()) {
                    throw new IllegalArgumentException("ResponseFormat.JsonSchema name must be non-blank");
                }
                Objects.requireNonNull(schema, "schema");
            }
        }

        static JsonSchema jsonSchema(String name, Schema schema) {
            return new JsonSchema(name, null, schema, true);
        }

        static JsonSchema jsonSchema(String name, String desc, Schema schema, boolean strict) {
            return new JsonSchema(name, desc, schema, strict);
        }
    }

    private static final ChatOptions DEFAULTS =
            new ChatOptions(null, null, null, List.of(), null, null, null, Map.of());

    private final Integer maxTokens;
    private final Double temperature;
    private final Double topP;
    private final List<String> stopSequences;
    private final ThinkingLevel thinkingLevel;
    private final ToolChoice toolChoice;
    private final ResponseFormat responseFormat;
    private final Map<String, Object> extraBody;

    ChatOptions(
            Integer maxTokens,
            Double temperature,
            Double topP,
            List<String> stopSequences,
            ThinkingLevel thinkingLevel,
            ToolChoice toolChoice,
            ResponseFormat responseFormat,
            Map<String, Object> extraBody) {
        this.maxTokens = maxTokens;
        this.temperature = temperature;
        this.topP = topP;
        this.stopSequences = stopSequences == null ? List.of() : List.copyOf(stopSequences);
        this.thinkingLevel = thinkingLevel;
        this.toolChoice = toolChoice;
        this.responseFormat = responseFormat;
        this.extraBody = JsonCodec.deepCopyMap(extraBody);
    }

    public static ChatOptions defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder(DEFAULTS);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public Integer maxTokens() {
        return maxTokens;
    }

    public Double temperature() {
        return temperature;
    }

    public Double topP() {
        return topP;
    }

    public List<String> stopSequences() {
        return stopSequences;
    }

    public ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    public ToolChoice toolChoice() {
        return toolChoice;
    }

    public ResponseFormat responseFormat() {
        return responseFormat;
    }

    public Map<String, Object> extraBody() {
        return extraBody;
    }

    public ChatOptions merge(ChatOptions override) {
        if (override == null) return this;
        return new ChatOptions(
                pick(override.maxTokens, maxTokens),
                pick(override.temperature, temperature),
                pick(override.topP, topP),
                override.stopSequences.isEmpty() ? stopSequences : override.stopSequences,
                pick(override.thinkingLevel, thinkingLevel),
                pick(override.toolChoice, toolChoice),
                pick(override.responseFormat, responseFormat),
                mergeMap(extraBody, override.extraBody));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ChatOptions other)) return false;
        return Objects.equals(maxTokens, other.maxTokens)
                && Objects.equals(temperature, other.temperature)
                && Objects.equals(topP, other.topP)
                && Objects.equals(stopSequences, other.stopSequences)
                && thinkingLevel == other.thinkingLevel
                && Objects.equals(toolChoice, other.toolChoice)
                && Objects.equals(responseFormat, other.responseFormat)
                && Objects.equals(extraBody, other.extraBody);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                maxTokens, temperature, topP, stopSequences, thinkingLevel, toolChoice, responseFormat, extraBody);
    }

    @Override
    public String toString() {
        return "ChatOptions[maxTokens=" + maxTokens + ", temperature=" + temperature + ", topP=" + topP
                + ", stopSequences=" + stopSequences + ", thinkingLevel=" + thinkingLevel + ", toolChoice="
                + toolChoice + ", responseFormat=" + responseFormat + ", extraBody="
                + SecretRedactor.redactObjectMap(extraBody) + "]";
    }

    public static final class Builder {
        private Integer maxTokens;
        private Double temperature;
        private Double topP;
        private List<String> stopSequences;
        private ThinkingLevel thinkingLevel;
        private ToolChoice toolChoice;
        private ResponseFormat responseFormat;
        private final Map<String, Object> extraBody = new LinkedHashMap<>();

        private Builder(ChatOptions s) {
            maxTokens = s.maxTokens;
            temperature = s.temperature;
            topP = s.topP;
            stopSequences = s.stopSequences;
            thinkingLevel = s.thinkingLevel;
            toolChoice = s.toolChoice;
            responseFormat = s.responseFormat;
            extraBody.putAll(s.extraBody);
        }

        public Builder maxTokens(Integer v) {
            maxTokens = v;
            return this;
        }

        public Builder temperature(Double v) {
            temperature = v;
            return this;
        }

        public Builder topP(Double v) {
            topP = v;
            return this;
        }

        public Builder stopSequences(List<String> v) {
            stopSequences = v == null ? List.of() : List.copyOf(v);
            return this;
        }

        public Builder thinkingLevel(ThinkingLevel v) {
            thinkingLevel = v;
            return this;
        }

        public Builder toolChoice(ToolChoice v) {
            toolChoice = v;
            return this;
        }

        public Builder responseFormat(ResponseFormat v) {
            responseFormat = v;
            return this;
        }

        public Builder extraBody(String key, Object value) {
            if (key != null) {
                if (value == null) extraBody.remove(key);
                else extraBody.put(key, value);
            }
            return this;
        }

        public Builder extraBody(Map<String, Object> values) {
            if (values != null) values.forEach(this::extraBody);
            return this;
        }

        public ChatOptions build() {
            return new ChatOptions(
                    maxTokens, temperature, topP, stopSequences, thinkingLevel, toolChoice, responseFormat, extraBody);
        }
    }

    private static <T> T pick(T override, T fallback) {
        return override != null ? override : fallback;
    }

    private static <K, V> Map<K, V> mergeMap(Map<K, V> a, Map<K, V> b) {
        if (b.isEmpty()) return a;
        if (a.isEmpty()) return b;
        Map<K, V> out = new LinkedHashMap<>(a);
        out.putAll(b);
        return out;
    }
}
