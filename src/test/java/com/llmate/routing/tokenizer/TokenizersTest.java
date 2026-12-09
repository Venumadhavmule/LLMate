package com.llmate.routing.tokenizer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.llmate.model.LlmChatRequest;
import com.llmate.routing.ContextWindowCheck;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.ServiceLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tokenizer SPI: default through ServiceLoader, override by property, and its use in the prompt estimate (round 267). */
class TokenizersTest {

    /** Counts every whitespace-separated word as 10 tokens, for the family "fake". */
    public static final class FakeProvider implements TokenizerProvider {
        @Override
        public TextTokenizer tokenizerFor(String model, Map<String, String> families) {
            return model.startsWith("fake") ? text -> text.trim().split("\\s+").length * 10 : null;
        }
    }

    private static LlmChatRequest prompt(String text) {
        return LlmChatRequest.builder().model("fake-1").userMessage(text).build();
    }

    @AfterEach
    void reset() {
        Tokenizers.configure(Map.of(), null);
    }

    @Test
    void theDefaultProviderIsFoundByServiceLoader() {
        assertThat(ServiceLoader.load(TokenizerProvider.class)).extracting(p -> p.getClass().getName())
                .containsExactly(HuggingFaceTokenizerProvider.class.getName());
    }

    @Test
    void withoutConfigurationNothingIsLoadedAndTheEstimateStays() {
        Tokenizers.configure(Map.of(), null);
        assertThat(Tokenizers.forModel("llama-3-8b")).isNull();
        int estimate = ContextWindowCheck.estimateTokens(prompt("one two three four"), "fake-1");
        assertThat(estimate).isLessThan(20); // heuristic: 18 chars / 4 + framing, not the 40 of the fake provider
    }

    @Test
    void aProviderClassFromThePropertyReplacesTheDefaultAndFeedsTheEstimate() {
        Tokenizers.configure(Map.of("fake", "unused"), FakeProvider.class.getName());
        assertThat(Tokenizers.forModel("fake-1")).isNotNull();
        assertThat(Tokenizers.forModel("other")).isNull();
        // 4 words x 10, plus the chat framing of one message (4 + 3)
        assertThat(ContextWindowCheck.estimateTokens(prompt("one two three four"), "fake-1")).isEqualTo(47);
    }

    @Test
    void aBadProviderClassFailsAtConfiguration() {
        assertThatThrownBy(() -> Tokenizers.configure(Map.of("x", "y"), "no.such.Provider"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tokenizer-provider");
        assertThatThrownBy(() -> Tokenizers.configure(Map.of("x", "y"), String.class.getName()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theLongestFamilyPrefixWinsWithOrWithoutTheProviderPart() {
        Map<String, String> fam = Map.of("llama", "a.json", "llama-3", "b.json", "mistral", "c.json");
        assertThat(HuggingFaceTokenizerProvider.familyOf("llama-3-8b", fam)).isEqualTo("llama-3");
        assertThat(HuggingFaceTokenizerProvider.familyOf("ollama/llama-3.1", fam)).isEqualTo("llama-3");
        assertThat(HuggingFaceTokenizerProvider.familyOf("Mistral-Large", fam)).isEqualTo("mistral");
        assertThat(HuggingFaceTokenizerProvider.familyOf("gpt-4o", fam)).isNull();
    }

    @Test
    void aTokenizerFileThatCannotBeLoadedMeansNoTokenizer() {
        Tokenizers.configure(Map.of("llama", "/no/such/tokenizer.json"), null);
        assertThat(Tokenizers.forModel("llama-3")).isNull();
        assertThat(ContextWindowCheck.estimateTokens(prompt("hello"), "llama-3")).isPositive();
    }

    @Test
    void aHuggingFaceTokenizerJsonCountsExactly(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tokenizer.json");
        Files.writeString(file, "{\"version\":\"1.0\",\"truncation\":null,\"padding\":null,\"added_tokens\":[],"
                + "\"normalizer\":null,\"pre_tokenizer\":{\"type\":\"Whitespace\"},\"post_processor\":null,\"decoder\":null,"
                + "\"model\":{\"type\":\"WordLevel\",\"vocab\":{\"[UNK]\":0,\"hello\":1,\"world\":2},\"unk_token\":\"[UNK]\"}}");
        Tokenizers.configure(Map.of("wordy", file.toString()), null);
        TextTokenizer t = Tokenizers.forModel("wordy-1");
        // DJL downloads its native library on first use: without network (or the library) there is no tokenizer
        assumeTrue(t != null, "Hugging Face native library not available here");
        assertThat(t.count("hello world hello")).isEqualTo(3);
    }
}
