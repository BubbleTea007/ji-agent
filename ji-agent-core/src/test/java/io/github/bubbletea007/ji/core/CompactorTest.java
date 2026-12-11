package io.github.bubbletea007.ji.core;

import org.junit.jupiter.api.Test;

import io.github.bubbletea007.ji.ai.JiException;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorTest {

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
