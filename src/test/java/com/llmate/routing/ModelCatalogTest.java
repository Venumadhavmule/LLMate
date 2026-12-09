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
    void bundledCatalogCarriesTheStatedAudioAndReasoningFlags() {
        ModelCatalog c = ModelCatalog.load(true, null);
        assertThat(c.find("googlegenai", "gemini-2.5-pro-preview-tts").orElseThrow().audioInput()).isFalse();
        assertThat(c.find("openai", "gpt-audio").orElseThrow().reasoning()).isFalse();
        assertThat(c.find("openai", "gpt-4o").orElseThrow().audioInput()).isNull(); // not stated: unknown, allowed
    }

    @Test
    void bundledCatalogPricesSpeechAndTranscriptionPerUnit() {
        ModelCatalog c = ModelCatalog.load(true, null);
        var tts = c.find("openai", "tts-1").orElseThrow();
        assertThat(tts.mode()).isEqualTo("audio_speech");
        assertThat(tts.charCost()).isEqualTo(15.0); // per million characters
        assertThat(c.find("openai", "whisper-1").orElseThrow().secondCost()).isEqualTo(0.0001);
    }

    @Test
    void cachePricesAreParsedAndBundled() throws Exception {
        var m = ModelCatalog.parse(new ObjectMapper().readTree("""
                {"a/b": {"input_cost_per_token": 1e-6, "cache_read_input_token_cost": 1e-7,
                         "cache_creation_input_token_cost": 1.25e-6}}"""));
        assertThat(m.get("a/b").cacheReadCost()).isCloseTo(0.1, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(m.get("a/b").cacheWriteCost()).isCloseTo(1.25, org.assertj.core.data.Offset.offset(1e-9));
        var bundled = ModelCatalog.load(true, null).find("anthropic", "claude-haiku-4-5").orElseThrow();
        assertThat(bundled.cacheReadCost()).isNotNull().isLessThan(bundled.inCost());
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
        LlmChatRequest huge = LlmChatRequest.builder().model("gpt-4o").userMessage("lorem ipsum dolor sit amet ".repeat(60_000)).build(); // ~360k tokens > 2 x 128k
        assertThatThrownBy(() -> check.check(huge, "openai", "gpt-4o")).hasMessageContaining("context window");
        // an explicit configured window wins over the catalog
        var strict = new ContextWindowCheck(Map.of("gpt-4o", 10), 1.0, ModelCatalog.load(true, null));
        LlmChatRequest mid = LlmChatRequest.builder().model("gpt-4o").userMessage("lorem ipsum dolor sit amet ".repeat(16)).build();
        assertThatThrownBy(() -> strict.check(mid, "openai", "gpt-4o")).hasMessageContaining("context window");
    }

    @Test
    void theContextWindowErrorNamesTheDeploymentAndItsWindow() {
        var strict = new ContextWindowCheck(Map.of("gpt-4o", 10), 1.0, ModelCatalog.load(true, null));
        LlmChatRequest mid = LlmChatRequest.builder().model("gpt-4o").userMessage("lorem ipsum dolor sit amet ".repeat(16)).build();
        assertThatThrownBy(() -> strict.check(mid, "dep-1", "gpt-4o")).hasMessageContaining("of dep-1/gpt-4o (10)");
    }

    @Test
    void tokenEstimateCountsNonAsciiPerCodePointAndAddsFraming() {
        LlmChatRequest ascii = LlmChatRequest.builder().userMessage("x".repeat(400)).build();
        assertThat(ContextWindowCheck.estimateTokens(ascii)).isEqualTo(100 + 4 + 3);
        LlmChatRequest cjk = LlmChatRequest.builder().userMessage("你好世界".repeat(25)).build(); // 100 code points
        assertThat(ContextWindowCheck.estimateTokens(cjk)).isEqualTo(100 + 4 + 3);
    }

    @Test
    void imagePriceFollowsQualityAndSize() throws Exception {
        var m = ModelCatalog.parse(new ObjectMapper().readTree("""
                {"a/img": {"imageCost": 0.04, "imageCostBySize": {"1024x1024": 0.04, "HD/1024x1024": 0.08, "256x256": 0.016}}}"""));
        var i = m.get("a/img");
        assertThat(i.imagePrice("1024x1024", "hd")).isEqualTo(0.08);
        assertThat(i.imagePrice("1024x1024", "standard")).isEqualTo(0.04);
        assertThat(i.imagePrice("256x256", "hd")).isEqualTo(0.016);
        assertThat(i.imagePrice("512x512", "standard")).isEqualTo(0.04);   // flat fallback
    }

    @Test
    void secondPriceIsReadInBothFormsAndNotScaled() throws Exception {
        var m = ModelCatalog.parse(new ObjectMapper().readTree(
                "{\"a/w\": {\"secondCost\": 0.0001}, \"a/x\": {\"mode\": \"audio_transcription\", \"input_cost_per_second\": 0.0002}}"));
        assertThat(m.get("a/w").secondCost()).isEqualTo(0.0001);
        assertThat(m.get("a/x").secondCost()).isEqualTo(0.0002);
    }

    @Test
    void imageAndCharacterPricesAreParsedAndPriceNonChatCalls() throws Exception {
        var m = ModelCatalog.parse(new ObjectMapper().readTree("""
                {"a/img": {"output_cost_per_image": 0.04}, "a/tts": {"input_cost_per_character": 1.5e-5}}"""));
        assertThat(m.get("a/img").imageCost()).isEqualTo(0.04);
        assertThat(m.get("a/tts").charCost()).isCloseTo(15.0, org.assertj.core.data.Offset.offset(1e-9));

        java.nio.file.Path f = java.nio.file.Files.createTempFile("cat", ".json");
        java.nio.file.Files.writeString(f, "{\"a/img\":{\"imageCost\":0.04},\"a/tts\":{\"charCost\":15.0}}");
        var props = new com.llmate.config.LlmateProperties();
        props.getRouting().setModelCatalogFile(f.toString());
        var registry = new com.llmate.provider.ProviderRegistry(java.util.List.of());
        var router = new LlmRouter(registry, props, new DeploymentRegistry(props, registry, java.util.List.of(), () -> 0.0));
        var gw = new com.llmate.gateway.LlmGateway(router, registry, java.util.List.of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        assertThat(gw.imageCostOfServed("a/img", 3)).isCloseTo(0.12, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(gw.characterCostOfServed("a/tts", 2000)).isCloseTo(0.03, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(gw.imageCostOfServed("a/other", 1)).isNull();
    }

    @Test
    void openAiFamilyModelsAreCountedWithARealTokenizerAndToolsAndImagesAdd() {
        var r = LlmChatRequest.builder().model("gpt-4o")
                .message(com.llmate.model.LlmMessage.user("Hello, world! How are you today?")).build();
        // "Hello, world! How are you today?" is 9 BPE tokens + 4 framing + 3 priming
        assertThat(ContextWindowCheck.estimateTokens(r, "gpt-4o")).isEqualTo(9 + 4 + 3);
        assertThat(ContextWindowCheck.estimateTokens(r, "claude-x")).isEqualTo(ContextWindowCheck.estimateTokens(r)); // heuristic
        var withTools = LlmChatRequest.builder().model("gpt-4o")
                .message(new com.llmate.model.LlmMessage(com.llmate.model.MessageRole.USER, "hi", null, null, java.util.List.of("u1", "u2")))
                .tools(java.util.List.of(Map.of("type", "function", "function", Map.of("name", "weather")))).build();
        assertThat(ContextWindowCheck.estimateTokens(withTools, "gpt-4o")).isGreaterThan(1 + 4 + 3 + 170);
        assertThat(ContextWindowCheck.estimateTokens(withTools, "claude-x")).isGreaterThan(170);
        assertThat(ContextWindowCheck.openAiFamily("o3-mini")).isTrue();
        assertThat(ContextWindowCheck.openAiFamily("llama3")).isFalse();
    }
}
