package com.llmate.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelCatalogTest {

    @Test
    void bundledCatalogKnowsCommonModelsByProviderAndByBareName() {
        ModelCatalog c = ModelCatalog.load(true, null);
        assertThat(c.size()).isGreaterThan(100);
        var gpt = c.find("openai", "gpt-4o").orElseThrow();
        assertThat(gpt.maxInputTokens()).isEqualTo(128000);
        assertThat(gpt.inCost()).isEqualTo(2.5);
        assertThat(gpt.tools()).isTrue();
        // an openai-compatible deployment of the same model still finds it by bare name
        assertThat(c.find("openai-compatible", "GPT-4o")).isPresent();
        assertThat(c.find("openai", "no-such-model")).isEmpty();
        assertThat(ModelCatalog.load(false, null).size()).isZero();
    }

    @Test
    void liteLlmFormatIsParsed() throws Exception {
        var node = new ObjectMapper().readTree("""
                {"sample_spec": {"max_input_tokens": "x"},
                 "my/model": {"max_input_tokens": 1000, "input_cost_per_token": 1e-6, "output_cost_per_token": 3e-6,
                              "mode": "chat", "supports_vision": true}}""");
        var m = ModelCatalog.parse(node);
        assertThat(m).containsOnlyKeys("my/model");
        var i = m.get("my/model");
        assertThat(i.maxInputTokens()).isEqualTo(1000);
        assertThat(i.inCost()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(i.blendedCost()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(i.vision()).isTrue();
    }

    @Test
    void contextWindowCheckUsesTheCatalogWhenNothingIsConfigured() {
        var check = new ContextWindowCheck(Map.of(), 2.0, ModelCatalog.load(true, null));
        LlmChatRequest ok = LlmChatRequest.builder().model("gpt-4o").userMessage("hello").build();
        check.check(ok, "openai", "gpt-4o");
        LlmChatRequest huge = LlmChatRequest.builder().model("gpt-4o").userMessage("x".repeat(1_100_000)).build(); // ~275k tokens > 2 x 128k
        assertThatThrownBy(() -> check.check(huge, "openai", "gpt-4o")).hasMessageContaining("context window");
        // an explicit configured window wins over the catalog
        var strict = new ContextWindowCheck(Map.of("gpt-4o", 10), 1.0, ModelCatalog.load(true, null));
        LlmChatRequest mid = LlmChatRequest.builder().model("gpt-4o").userMessage("x".repeat(400)).build();
        assertThatThrownBy(() -> strict.check(mid, "openai", "gpt-4o")).hasMessageContaining("context window");
    }

    @Test
    void tokenEstimateCountsNonAsciiPerCodePointAndAddsFraming() {
        LlmChatRequest ascii = LlmChatRequest.builder().userMessage("x".repeat(400)).build();
        assertThat(ContextWindowCheck.estimateTokens(ascii)).isEqualTo(100 + 4 + 3);
        LlmChatRequest cjk = LlmChatRequest.builder().userMessage("你好世界".repeat(25)).build(); // 100 code points
        assertThat(ContextWindowCheck.estimateTokens(cjk)).isEqualTo(100 + 4 + 3);
    }
}
