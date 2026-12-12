package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmFailureKind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FallbackChainsTest {

    @Test
    void legacyFlatListIsTheDefaultChain() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().setFallbacks(List.of("a/x", "b/y"));
        FallbackChains fc = new FallbackChains(p);
        assertThat(fc.chainFor(LlmFailureKind.INTERNAL_SERVER, List.of("whatever"))).containsExactly("a/x", "b/y");
    }

    @Test
    void groupChainBeatsStarAndKeysAreCaseInsensitive() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().getFallbackChains().put("GPT-4o", List.of("claude/c"));
        p.getRouting().getFallbackChains().put("*", List.of("ollama/l"));
        FallbackChains fc = new FallbackChains(p);
        assertThat(fc.chainFor(LlmFailureKind.TIMEOUT, List.of("gpt-4o"))).containsExactly("claude/c");
        assertThat(fc.chainFor(LlmFailureKind.TIMEOUT, List.of("other"))).containsExactly("ollama/l");
    }

    @Test
    void providerPrefixedAndBareSpellingsMatchEachOther() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().getFallbackChains().put("openai/gpt-4o", List.of("claude/c"));
        p.getRouting().getFallbackChains().put("mini", List.of("ollama/l"));
        FallbackChains fc = new FallbackChains(p);
        assertThat(fc.chainFor(LlmFailureKind.TIMEOUT, List.of("gpt-4o"))).containsExactly("claude/c");
        assertThat(fc.chainFor(LlmFailureKind.TIMEOUT, List.of("azure/mini"))).containsExactly("ollama/l");
        assertThat(fc.chainFor(LlmFailureKind.TIMEOUT, List.of("other"))).isEmpty();
    }

    @Test
    void typedFailuresUseOnlyTheirOwnChain() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().getFallbackChains().put("*", List.of("regular/r"));
        p.getRouting().getContextWindowFallbacks().put("g", List.of("big/b"));
        FallbackChains fc = new FallbackChains(p);
        assertThat(fc.chainFor(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, List.of("g"))).containsExactly("big/b");
        assertThat(fc.chainFor(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, List.of("zzz"))).isEmpty();
        assertThat(fc.chainFor(LlmFailureKind.CONTENT_POLICY, List.of("g"))).isEmpty();
    }

    @Test
    void maxFallbacksTruncatesAndBadRequestCanBeDisabled() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().setFallbacks(List.of("a/1", "a/2", "a/3"));
        p.getRouting().setMaxFallbacks(2);
        assertThat(new FallbackChains(p).chainFor(LlmFailureKind.INTERNAL_SERVER, List.of("g"))).hasSize(2);
        p.getRouting().setFallbackOnBadRequest(false);
        assertThat(new FallbackChains(p).chainFor(LlmFailureKind.BAD_REQUEST, List.of("g"))).isEmpty();
    }
}
