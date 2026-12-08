package io.github.bubbletea007.ji.ai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable per-request generation options modeled as a compact Java 21 {@code record}. */
public record ChatOptions(
        Integer maxTokens,
        Double temperature,
        Double topP,
        List<String> stopSequences,
        ThinkingLevel thinkingLevel,
        Integer thinkingBudget,
        ToolChoice toolChoice,
        ResponseFormat responseFormat,
        Map<String, Object> extraBody) {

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
                Objects.requireNonNull(name, "name");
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
            new ChatOptions(null, null, null, List.of(), null, null, null, null, Map.of());

    public ChatOptions {
        stopSequences = stopSequences == null ? List.of() : List.copyOf(stopSequences);
        extraBody = JsonCodec.immutableMap(extraBody);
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

    public ChatOptions merge(ChatOptions override) {
        if (override == null) return this;
        return new ChatOptions(
                pick(override.maxTokens, maxTokens),
                pick(override.temperature, temperature),
                pick(override.topP, topP),
                override.stopSequences.isEmpty() ? stopSequences : override.stopSequences,
                pick(override.thinkingLevel, thinkingLevel),
                pick(override.thinkingBudget, thinkingBudget),
                pick(override.toolChoice, toolChoice),
                pick(override.responseFormat, responseFormat),
                mergeMap(extraBody, override.extraBody));
    }

    public static final class Builder {
        private Integer maxTokens, thinkingBudget;
        private Double temperature, topP;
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
            thinkingBudget = s.thinkingBudget;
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

        public Builder thinkingBudget(Integer v) {
            thinkingBudget = v;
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

        public Builder extra(String k, Object v) {
            if (k != null) {
                if (v == null) extraBody.remove(k);
                else extraBody.put(k, v);
            }
            return this;
        }

        public ChatOptions build() {
            return new ChatOptions(
                    maxTokens,
                    temperature,
                    topP,
                    stopSequences,
                    thinkingLevel,
                    thinkingBudget,
                    toolChoice,
                    responseFormat,
                    extraBody);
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
