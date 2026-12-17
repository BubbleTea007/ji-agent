package io.github.bubbletea007.ji.ai;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.middleware.Compactor;
import io.github.bubbletea007.ji.session.SessionEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultimodalContentTest {

    @Test
    void autoDetectsImageAndDocumentMimeTypesFromMagicBytesDataUriAndExtensions() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A};
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        byte[] gif = {'G', 'I', 'F', '8', '9', 'a'};
        byte[] webp = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};

        assertThat(Content.image(png).mimeType()).isEqualTo("image/png");
        assertThat(Content.image(jpeg).mimeType()).isEqualTo("image/jpeg");
        assertThat(Content.image(gif).mimeType()).isEqualTo("image/gif");
        assertThat(Content.image(webp).mimeType()).isEqualTo("image/webp");
        assertThat(Content.image(Base64.getEncoder().encodeToString(png)).mimeType())
                .isEqualTo("image/png");
        assertThat(Content.image("data:image/jpeg;base64,/9j/4AAQ").mimeType()).isEqualTo("image/jpeg");
        assertThat(Content.image("https://cdn.example.com/pic.webp?sig=1").mimeType())
                .isEqualTo("image/webp");
        assertThat(Content.image("https://cdn.example.com/signed-object").mimeType())
                .isEmpty();

        assertThat(Content.pdf("https://cdn.example.com/docs/contract.pdf?token=x"))
                .satisfies(doc -> {
                    assertThat(doc.isUrl()).isTrue();
                    assertThat(doc.mimeType()).isEqualTo("application/pdf");
                    assertThat(doc.filename()).isEqualTo("contract.pdf");
                });
        assertThat(Content.document("%PDF-1.7\n...".getBytes(StandardCharsets.UTF_8), "attachment")
                        .mimeType())
                .isEqualTo("application/pdf");
        assertThat(Content.document("a,b\n1,2".getBytes(StandardCharsets.UTF_8), "sales.csv")
                        .mimeType())
                .isEqualTo("text/csv");

        assertThatThrownBy(() -> Content.image(new byte[] {1, 2, 3, 4}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mimeType");
        assertThatThrownBy(() -> Content.document(new byte[] {1, 2, 3, 4}, "blob.bin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mimeType");
    }

    @Test
    void documentAndImageUrlRoundTripThroughJsonCodecAndSessionEntry() {
        Content.Document pdf = Content.pdf("%PDF-1.4".getBytes(StandardCharsets.UTF_8), "invoice.pdf");
        Content.Document pdfUrl = Content.pdf("https://cdn.example.com/contract.pdf");
        Content.Image imgUrl = Content.image("https://cdn.example.com/receipt.png");

        assertThat(pdf.isUrl()).isFalse();
        assertThat(pdf.mimeType()).isEqualTo("application/pdf");
        assertThat(pdf.filename()).isEqualTo("invoice.pdf");
        assertThat(pdfUrl.isUrl()).isTrue();
        assertThat(pdfUrl.filename()).isEqualTo("contract.pdf");
        assertThat(imgUrl.isUrl()).isTrue();
        assertThat(imgUrl.mimeType()).isEqualTo("image/png");

        Message.User msg = Message.user(List.of(Content.text("Audit these"), pdf, pdfUrl, imgUrl));
        String json = JsonCodec.write(msg);
        Message decoded = JsonCodec.read(json, Message.class);
        assertThat(decoded).isEqualTo(msg);

        SessionEntry.Message entry = new SessionEntry.Message("e1", null, Instant.parse("2026-12-17T00:00:00Z"), msg);
        SessionEntry reloaded = SessionEntry.fromJson(entry.toJson());
        assertThat(reloaded).isEqualTo(entry);

        assertThat(Compactor.of(new FauxChatModel()).estimateTokens(List.of(msg)))
                .isGreaterThanOrEqualTo(5_000);
    }

    @Test
    @SuppressWarnings("unchecked")
    void openAiChatAndResponsesMapDocumentAndImageUrlCorrectly() {
        ModelInfo info = new ModelInfo("openai", "gpt-6.2-sol", 200_000, true);
        Prompt prompt = new Prompt(
                null,
                List.of(Message.user(List.of(
                        Content.text("Check"),
                        Content.image("https://cdn.example.com/pic.png"),
                        Content.pdf("JVBERi0x", "invoice.pdf"),
                        Content.pdf("https://cdn.example.com/spec.pdf", "")))),
                List.of());
        ChatModel.Request req = new ChatModel.Request(info, prompt, ChatOptions.defaults());

        Map<String, Object> chatBody = OpenAiProtocols.chatCompletions(info).buildBody(req);
        List<Map<String, Object>> chatMsgs = (List<Map<String, Object>>) chatBody.get("messages");
        List<Map<String, Object>> chatParts =
                (List<Map<String, Object>>) chatMsgs.getFirst().get("content");
        assertThat(chatParts.get(1))
                .containsEntry("type", "image_url")
                .extracting("image_url")
                .isEqualTo(Map.of("url", "https://cdn.example.com/pic.png"));
        assertThat(chatParts.get(2))
                .containsEntry("type", "file")
                .extracting("file")
                .isEqualTo(Map.of("filename", "invoice.pdf", "file_data", "data:application/pdf;base64,JVBERi0x"));
        assertThat(chatParts.get(3))
                .containsEntry("type", "file")
                .extracting("file")
                .isEqualTo(Map.of("file_url", "https://cdn.example.com/spec.pdf"));

        Map<String, Object> respBody = OpenAiProtocols.responses(info).buildBody(req);
        List<Map<String, Object>> input = (List<Map<String, Object>>) respBody.get("input");
        List<Map<String, Object>> respParts =
                (List<Map<String, Object>>) input.getFirst().get("content");
        assertThat(respParts.get(1))
                .containsEntry("type", "input_image")
                .containsEntry("image_url", "https://cdn.example.com/pic.png");
        assertThat(respParts.get(2))
                .containsEntry("type", "input_file")
                .containsEntry("filename", "invoice.pdf")
                .containsEntry("file_data", "data:application/pdf;base64,JVBERi0x");
        assertThat(respParts.get(3))
                .containsEntry("type", "input_file")
                .containsEntry("file_url", "https://cdn.example.com/spec.pdf");
    }

    @Test
    @SuppressWarnings("unchecked")
    void anthropicMapsDocumentAndImageUrlCorrectly() {
        ModelInfo info = new ModelInfo("anthropic", "claude-sonnet-5-5", 200_000, true);
        Prompt prompt = new Prompt(
                null,
                List.of(Message.user(List.of(
                        Content.image("https://cdn.example.com/a.jpg"),
                        Content.pdf("data:application/pdf;base64,JVBERi0x", "report.pdf"),
                        Content.pdf("https://cdn.example.com/remote.pdf", "")))),
                List.of());

        Map<String, Object> body =
                new AnthropicProtocol(info).buildBody(new ChatModel.Request(info, prompt, ChatOptions.defaults()));
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) body.get("messages");
        List<Map<String, Object>> blocks =
                (List<Map<String, Object>>) msgs.getFirst().get("content");

        assertThat(blocks.get(0))
                .containsEntry("type", "image")
                .containsEntry("source", Map.of("type", "url", "url", "https://cdn.example.com/a.jpg"));
        assertThat(blocks.get(1))
                .containsEntry("type", "document")
                .containsEntry("title", "report.pdf")
                .containsEntry("source", Map.of("type", "base64", "media_type", "application/pdf", "data", "JVBERi0x"));
        assertThat(blocks.get(2))
                .containsEntry("type", "document")
                .containsEntry("source", Map.of("type", "url", "url", "https://cdn.example.com/remote.pdf"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void geminiMapsDocumentAndImageUrlInUserAndToolResults() {
        ModelInfo info = new ModelInfo("google", "gemini-4-neon", 200_000, true);
        Prompt prompt = new Prompt(
                null,
                List.of(
                        Message.user(List.of(
                                Content.image("https://cdn.example.com/photo.png"),
                                Content.pdf("JVBERi0x", "doc.pdf"),
                                Content.pdf("gs://bucket/contract.pdf"))),
                        new Message.Assistant(
                                List.of(Content.toolCall("t1", "fetch_pdf", Map.of())),
                                "google",
                                "gemini-4-neon",
                                Usage.ZERO,
                                StopReason.TOOL_USE,
                                null),
                        Message.toolResult(
                                "t1", "fetch_pdf", List.of(Content.text("ok"), Content.pdf("QUJD", "res.pdf")), false)),
                List.of());

        Map<String, Object> body =
                new GeminiProtocol(info).buildBody(new ChatModel.Request(info, prompt, ChatOptions.defaults()));
        List<Map<String, Object>> contents = (List<Map<String, Object>>) body.get("contents");
        List<Map<String, Object>> userParts =
                (List<Map<String, Object>>) contents.get(0).get("parts");

        assertThat(userParts.get(0))
                .containsEntry(
                        "fileData", Map.of("mimeType", "image/png", "fileUri", "https://cdn.example.com/photo.png"));
        assertThat(userParts.get(1))
                .containsEntry("inlineData", Map.of("mimeType", "application/pdf", "data", "JVBERi0x"));
        assertThat(userParts.get(2))
                .containsEntry(
                        "fileData", Map.of("mimeType", "application/pdf", "fileUri", "gs://bucket/contract.pdf"));

        List<Map<String, Object>> toolParts =
                (List<Map<String, Object>>) contents.get(2).get("parts");
        assertThat(toolParts).hasSize(2);
        assertThat(toolParts.get(1)).containsEntry("inlineData", Map.of("mimeType", "application/pdf", "data", "QUJD"));
    }
}
