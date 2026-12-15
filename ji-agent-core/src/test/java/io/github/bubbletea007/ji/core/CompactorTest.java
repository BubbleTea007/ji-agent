package io.github.bubbletea007.ji.core;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.FauxChatModel;
import io.github.bubbletea007.ji.ai.JiException;
import io.github.bubbletea007.ji.ai.Message;
import io.github.bubbletea007.ji.ai.ModelInfo;
import io.github.bubbletea007.ji.middleware.Compactor;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorTest {

    @Test
    void compactionRecordsSummarizerProviderAndModel() {
        FauxChatModel summarizer = new FauxChatModel(ModelInfo.of("test", "summarizer")).enqueueText("summary");
        Compactor compactor = Compactor.of(summarizer, 1, 1);

        Optional<Compaction> compaction =
                compactor.summarize(List.of(Message.user("one"), Message.user("two"), Message.user("three")), null);

        assertThat(compaction).isPresent();
        assertThat(compaction.get().details()).containsEntry("provider", "test").containsEntry("modelId", "summarizer");
    }

    @Test
    void overflowDetectionGuardsAgainstPrefixedCodesButCatchesBodyLimits() {
        assertThat(Compactor.isContextOverflow(new JiException(JiException.Code.PROVIDER, "plugin_request_too_large")))
                .isFalse();
        assertThat(Compactor.isContextOverflow(
                        new JiException(JiException.Code.PROVIDER, "decoded body exceeds 50331648 bytes")))
                .isTrue();
    }

    @Test
    void cjkAwareTokenEstimationIsConservative() {
        assertThat(Compactor.estimateTextTokens("你好世界测试文本")).isGreaterThan(Compactor.estimateTextTokens("abcdefgh"));
    }
}
