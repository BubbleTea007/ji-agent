package io.github.bubbletea007.ji.ai;

import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/** Typed content blocks carried inside {@link Message}s. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = Content.Text.class, name = "text"),
    @JsonSubTypes.Type(value = Content.Thinking.class, name = "thinking"),
    @JsonSubTypes.Type(value = Content.Image.class, name = "image"),
    @JsonSubTypes.Type(value = Content.ToolCall.class, name = "toolCall")
})
public sealed interface Content permits Content.Text, Content.Thinking, Content.Image, Content.ToolCall {

    record Text(String text) implements Content {
        public Text {
            text = text == null ? "" : text;
        }
    }

    record Thinking(String thinking, String signature, boolean redacted) implements Content {
        public Thinking {
            thinking = thinking == null ? "" : thinking;
        }

        public Thinking(String thinking) {
            this(thinking, null, false);
        }
    }

    record Image(String data, String mimeType) implements Content {
        public Image {
            Objects.requireNonNull(data, "data");
            Objects.requireNonNull(mimeType, "mimeType");
        }
    }

    record ToolCall(String id, String name, Map<String, Object> arguments) implements Content {
        public ToolCall {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            arguments = JsonCodec.deepCopyMap(arguments);
        }
    }

    static Text text(String v) {
        return new Text(v);
    }

    static Thinking thinking(String v) {
        return new Thinking(v);
    }

    static Image image(String base64, String mimeType) {
        return new Image(base64, mimeType);
    }

    static ToolCall toolCall(String id, String name, Map<String, Object> args) {
        return new ToolCall(id, name, args);
    }
}
