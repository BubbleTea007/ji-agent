package io.github.bubbletea007.ji.ai;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecretRedactorTest {

    @Test
    void detectsSensitiveKeysAndHeadersCaseInsensitively() {
        assertThat(SecretRedactor.isSensitiveKey("Authorization")).isTrue();
        assertThat(SecretRedactor.isSensitiveKey("X-Api-Key")).isTrue();
        assertThat(SecretRedactor.isSensitiveKey("OPENAI_API_KEY")).isTrue();
        assertThat(SecretRedactor.isSensitiveKey("CUSTOM_DB_PASSWORD")).isTrue();
        assertThat(SecretRedactor.isSensitiveKey("X-Tenant")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("max_tokens")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("max_output_tokens")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("prompt_tokens")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("total_tokens")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("TOKENIZERS_PARALLELISM")).isFalse();
        assertThat(SecretRedactor.isSensitiveKey("access_token")).isTrue();
        assertThat(SecretRedactor.isSensitiveKey("token")).isTrue();

        ChatOptions opts = ChatOptions.builder()
                .extraBody("api_key", "sk-hidden")
                .extraBody("max_tokens", 512)
                .build();
        assertThat(opts.toString())
                .contains("api_key=***")
                .contains("max_tokens=512")
                .doesNotContain("sk-hidden");

        assertThat(SecretRedactor.redactUrl("http://user:pass@proxy.local:8080/mcp?api_key=sk-1&foo=bar"))
                .isEqualTo("http://***@proxy.local:8080/mcp?api_key=***&foo=bar");
    }

    @Test
    void scrubsEnvironmentWithCaseInsensitiveAllowlistAndKeepsSafeEntries() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("OPENAI_API_KEY", "sk-secret");
        env.put("CUSTOM_DB_PASSWORD", "pw");
        env.put("ALLOWED_TOKEN", "keep");
        env.put("AWS_REGION", "us-east-1");

        SecretRedactor.scrubEnvironment(env, Set.of("allowed_token"));

        assertThat(env)
                .containsEntry("PATH", "/usr/bin")
                .containsEntry("ALLOWED_TOKEN", "keep")
                .doesNotContainKeys("OPENAI_API_KEY", "CUSTOM_DB_PASSWORD", "AWS_REGION");
    }

    @Test
    void redactsMapsAndNestedStructuresWithoutMutatingInput() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer secret");
        headers.put("X-Tenant", "acme");
        Map<String, String> redacted = SecretRedactor.redactStringMap(headers);
        assertThat(redacted).containsEntry("Authorization", "***").containsEntry("X-Tenant", "acme");
        assertThat(headers).containsEntry("Authorization", "Bearer secret");

        Map<String, Object> body = Map.of(
                "apiKey", "secret-key",
                "nested", Map.of("token", "t", "value", 1),
                "list", List.of(Map.of("password", "p"), "plain"));
        Map<String, Object> redactedBody = SecretRedactor.redactObjectMap(body);
        assertThat(redactedBody).containsEntry("apiKey", "***");
        assertThat(redactedBody.toString()).doesNotContain("secret-key", "password=p");
    }

    @Test
    void httpInterceptorCallToStringRedactsHeadersAndBodyValues() {
        ModelInfo info = ModelInfo.of("test", "m");
        ChatModel.Request request = new ChatModel.Request(
                info, Prompt.of("system-secret", List.of(Message.user("user-secret"))), ChatOptions.defaults());
        HttpInterceptor.Call call = new HttpInterceptor.Call(
                request,
                URI.create("https://api.example.test/v1/chat"),
                Map.of("Authorization", "Bearer sk-secret", "X-Tenant", "acme"),
                Map.of("input", "body-secret"),
                CancellationToken.none(),
                null,
                null);

        assertThat(call.toString())
                .contains("https://api.example.test/v1/chat")
                .contains("X-Tenant=acme")
                .contains("Authorization=***")
                .contains("bodyKeys=[input]")
                .doesNotContain("sk-secret", "body-secret", "system-secret", "user-secret");
        assertThat(call.withHeader("X-Extra", "v").headers()).containsEntry("X-Extra", "v");
        assertThat(call.withBody("flag", true).body()).containsEntry("flag", true);
    }
}
