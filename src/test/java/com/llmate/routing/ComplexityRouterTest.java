package com.llmate.routing;

import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.llmate.routing.ComplexityRouter.Tier.*;
import static org.assertj.core.api.Assertions.assertThat;

class ComplexityRouterTest {

    @Test
    void classifiesByLengthKeywordsAndCode() {
        assertThat(ComplexityRouter.classify("hello")).isEqualTo(SIMPLE);
        assertThat(ComplexityRouter.classify("Summarise the following paragraph about the history of the Roman empire and its main emperors in a few sentences, please."))
                .isIn(SIMPLE, MEDIUM);
        assertThat(ComplexityRouter.classify("Why does this fail? ```def f(x): return x/0``` Explain why step by step and analyze the trade-off of each fix, then propose an optimised architecture for the module " + "x".repeat(400)))
                .isIn(COMPLEX, REASONING);
        assertThat(ComplexityRouter.classify("Prove step by step that the sum of two even numbers is even, derive the general case and analyze edge cases"))
                .isIn(COMPLEX, REASONING);
    }

    @Test
    void tierModelFallsBackToTheNearestConfiguredTier() {
        Map<String, String> tiers = Map.of("simple", "fast", "complex", "big");
        assertThat(ComplexityRouter.modelFor(SIMPLE, tiers)).isEqualTo("fast");
        assertThat(ComplexityRouter.modelFor(MEDIUM, tiers)).isEqualTo("fast");
        assertThat(ComplexityRouter.modelFor(REASONING, tiers)).isEqualTo("big");
        assertThat(ComplexityRouter.modelFor(SIMPLE, Map.of("reasoning", "r"))).isEqualTo("r");
        assertThat(ComplexityRouter.modelFor(SIMPLE, Map.of())).isNull();
    }

    @Test
    void boundariesAndKeywordRulesAreConfigurable() {
        assertThat(ComplexityRouter.classify("hello", Map.of(), Map.of())).isEqualTo(SIMPLE);
        assertThat(ComplexityRouter.classify("hello", Map.of("simple-medium", -5), Map.of())).isEqualTo(MEDIUM);
        assertThat(ComplexityRouter.classify("hello there", Map.of(), Map.of("complex", java.util.List.of("GDPR")))).isEqualTo(SIMPLE);
        assertThat(ComplexityRouter.classify("hello about gdpr", Map.of(), Map.of("complex", java.util.List.of("GDPR")))).isEqualTo(COMPLEX);
    }

    @Test
    void severalLastUserMessagesCanBeScoredTogether() {
        LlmChatRequest r = LlmChatRequest.builder().model("auto").userMessage("one").userMessage("two").userMessage("three").build();
        assertThat(ComplexityRouter.lastUserTexts(r, 2)).isEqualTo("two\nthree");
        assertThat(ComplexityRouter.lastUserTexts(r, 10)).isEqualTo("one\ntwo\nthree");
    }

    @Test
    void lastUserTextIsUsed() {
        LlmChatRequest r = LlmChatRequest.builder().model("auto").userMessage("first").userMessage("second").build();
        assertThat(ComplexityRouter.lastUserText(r)).isEqualTo("second");
    }
}
