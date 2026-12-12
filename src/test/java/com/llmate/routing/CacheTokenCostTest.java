package com.llmate.routing;

import com.llmate.model.LlmUsage;
import com.llmate.provider.UsageDetails;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Prompt-cache tokens: read from the native usage, billed at the cache prices. */
class CacheTokenCostTest {

    public record OpenAiLike(Details promptTokensDetails) {
        public record Details(Optional<Long> cachedTokens) {
        }
    }

    public record AnthropicLike(Optional<Long> cacheReadInputTokens, Optional<Long> cacheCreationInputTokens) {
    }

    @Test
    void openAiCachedTokensStayInsidePrompt() {
        var u = UsageDetails.apply(LlmUsage.of(1000, 10),
                (Object) new OpenAiLike(new OpenAiLike.Details(Optional.of(600L))));
        assertThat(u.getPromptTokens()).isEqualTo(1000);
        assertThat(u.getCachedTokens()).isEqualTo(600);
        assertThat(u.getCacheCreationTokens()).isZero();
    }

    public record WithReasoning(Details completionTokensDetails) {
        public record Details(Optional<Long> reasoningTokens) {
        }
    }

    @Test
    void reasoningTokensAreReadFromCompletionDetails() {
        var u = UsageDetails.apply(LlmUsage.of(10, 500),
                (Object) new WithReasoning(new WithReasoning.Details(Optional.of(400L))));
        assertThat(u.getReasoningTokens()).isEqualTo(400);
        assertThat(u.getCompletionTokens()).isEqualTo(500);
    }

    @Test
    void anthropicCacheTokensAreAddedToPrompt() {
        var u = UsageDetails.apply(LlmUsage.of(100, 10),
                (Object) new AnthropicLike(Optional.of(300L), Optional.of(50L)));
        assertThat(u.getPromptTokens()).isEqualTo(450);
        assertThat(u.getTotalTokens()).isEqualTo(460);
        assertThat(u.getCachedTokens()).isEqualTo(300);
        assertThat(u.getCacheCreationTokens()).isEqualTo(50);
    }

    @Test
    void unknownNativeUsageLeavesUsageUnchanged() {
        var base = LlmUsage.of(5, 6);
        assertThat(UsageDetails.apply(base, (Object) "x")).isSameAs(base);
        assertThat(UsageDetails.apply(base, (Object) null)).isSameAs(base);
    }

    @Test
    void cachedTokensBilledAtCachePriceElseInputPrice() {
        LlmUsage u = new LlmUsage(1000, 100, 1100, 600, 100);
        var c = CostCalculator.of(new double[] {10, 20, 1, 12.5}, u);
        assertThat(c.input()).isCloseTo(300 * 10 / 1e6, within(1e-12));
        assertThat(c.cacheRead()).isCloseTo(600 * 1 / 1e6, within(1e-12));
        assertThat(c.cacheWrite()).isCloseTo(100 * 12.5 / 1e6, within(1e-12));
        var plain = CostCalculator.of(new double[] {10, 20}, u);
        assertThat(plain.total()).isCloseTo((1000 * 10 + 100 * 20) / 1e6, within(1e-12));
        var nan = CostCalculator.of(new double[] {10, 20, Double.NaN, Double.NaN}, u);
        assertThat(nan.total()).isCloseTo(plain.total(), within(1e-12));
    }

    @Test
    void promptAboveTheTierThresholdIsBilledAtTheTierPrice() {
        double[] price = {1, 2, Double.NaN, Double.NaN, 1000, 3, 6, Double.NaN, Double.NaN};
        var below = CostCalculator.of(price, LlmUsage.of(1000, 100));
        var above = CostCalculator.of(price, LlmUsage.of(1001, 100));
        assertThat(below.input()).isCloseTo(1000 * 1 / 1e6, within(1e-12));
        assertThat(below.output()).isCloseTo(100 * 2 / 1e6, within(1e-12));
        assertThat(above.input()).isCloseTo(1001 * 3 / 1e6, within(1e-12));
        assertThat(above.output()).isCloseTo(100 * 6 / 1e6, within(1e-12));
    }

    @Test
    void groupPricingGivesTheRangeOfThePricedDeployments() {
        var r = CostCalculator.groupPricing(java.util.Arrays.asList(new double[] {1, 4}, null, new double[] {3, 2}), 3);
        org.assertj.core.api.Assertions.assertThat(r).containsEntry("pricedDeployments", 2).containsEntry("deployments", 3)
                .containsEntry("inputCostPerMillion", java.util.Map.of("min", 1.0, "max", 3.0))
                .containsEntry("outputCostPerMillion", java.util.Map.of("min", 2.0, "max", 4.0));
        org.assertj.core.api.Assertions.assertThat(CostCalculator.groupPricing(java.util.Arrays.asList((double[]) null), 1)).isNull();
    }
}
