package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Startup refuses NaN, infinite or negative prices, budgets and weights (LiteLLM router_utils/deployment_numbers). */
class DeploymentNumberChecksTest {

    private static void build(LlmateProperties.ModelEntry e) {
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(e)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        new DeploymentRegistry(props, registry, List.of(new ParityPhaseATest.FakeFactory()), () -> 0.0);
    }

    private static LlmateProperties.ModelEntry entry() {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        return e;
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0})
    void aBadPriceIsRefusedNamingTheField(double bad) {
        LlmateProperties.ModelEntry e = entry();
        e.setInputCostPerMillion(bad);
        assertThatThrownBy(() -> build(e)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("llmate.model-list[0]").hasMessageContaining("'input-cost-per-million'");
    }

    @Test
    void aBadBudgetOrWeightIsRefused() {
        LlmateProperties.ModelEntry budget = entry();
        budget.setMaxBudget(Double.NaN);
        budget.setBudgetDuration(java.time.Duration.ofHours(1));
        assertThatThrownBy(() -> build(budget)).hasMessageContaining("'max-budget'");

        LlmateProperties.ModelEntry weight = entry();
        weight.setWeight(Double.POSITIVE_INFINITY);
        assertThatThrownBy(() -> build(weight)).hasMessageContaining("'weight' must be a finite number > 0");
    }

    @Test
    void validNumbersStillStart() {
        LlmateProperties.ModelEntry e = entry();
        e.setInputCostPerMillion(0.0);
        e.setOutputCostPerMillion(3.5);
        e.setWeight(2.0);
        assertThatCode(() -> build(e)).doesNotThrowAnyException();
    }
}
