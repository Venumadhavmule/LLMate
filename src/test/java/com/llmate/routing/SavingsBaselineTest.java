package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmUsage;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** LiteLLM {@code savings_baseline}: the counterfactual is the priciest model of the hardest complexity tier. */
class SavingsBaselineTest {

    private static Rig rig(Map<String, String> tiers, FakeAdapter a) {
        return new Rig().configure(p -> {
            p.getRouting().setComplexityEnabled(true);
            p.getRouting().setComplexityTiers(tiers);
        }).build(a);
    }

    private static FakeAdapter adapter() {
        var res = ok("openai", "hi");
        res.setUsage(LlmUsage.of(1_000_000, 0));
        return new FakeAdapter("openai").then(() -> res);
    }

    @Test
    void aCheapTierSavesAgainstTheHardestTiersModel() {
        var r = rig(Map.of("simple", "openai/gpt-4o-mini", "reasoning", "openai/gpt-4o"), adapter());
        var res = r.gateway.chat(LlmChatRequest.builder().model("auto").userMessage("hello").build());
        assertThat(res.getServedBy()).isEqualTo("openai/gpt-4o-mini");
        assertThat(res.getCost()).isCloseTo(0.15, within(1e-9));
        assertThat(res.getSavings()).isCloseTo(2.5 - 0.15, within(1e-9));
    }

    @Test
    void aCallNotRoutedByTheComplexityRouterHasNoSavings() {
        var r = rig(Map.of("simple", "openai/gpt-4o-mini", "reasoning", "openai/gpt-4o"), adapter());
        var res = r.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o-mini").userMessage("hi").build());
        assertThat(res.getSavings()).isNull();
    }

    @Test
    void noPricedBaselineMeansNoSavings() {
        var r = rig(Map.of("simple", "openai/gpt-4o-mini", "reasoning", "openai/not-a-priced-model"), adapter());
        var res = r.gateway.chat(LlmChatRequest.builder().model("auto").userMessage("hello").build());
        assertThat(res.getSavings()).isNull();
    }
}
