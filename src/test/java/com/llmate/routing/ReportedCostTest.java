package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmUsage;
import com.llmate.provider.UsageDetails;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** A cost reported by the provider ({@code usage.cost}) is read from the native usage and kept on {@link LlmUsage}. */
class ReportedCostTest {

    public record WithCost(Optional<Double> cost) { }

    @Test
    void aCostAccessorIsRead() {
        var u = UsageDetails.apply(LlmUsage.of(10, 5), (Object) new WithCost(Optional.of(0.0042)));
        assertThat(u.getReportedCost()).isEqualTo(0.0042);
        assertThat(u.getPromptTokens()).isEqualTo(10);
    }

    @Test
    void theOpenAiSdkKeepsTheUnknownCostFieldInItsAdditionalProperties() {
        var sdk = com.openai.models.completions.CompletionUsage.builder().promptTokens(10).completionTokens(5)
                .totalTokens(15).putAdditionalProperty("cost", com.openai.core.JsonValue.from(0.5)).build();
        var u = UsageDetails.apply(LlmUsage.of(10, 5), (Object) sdk);
        assertThat(u.getReportedCost()).isEqualTo(0.5);
    }

    @Test
    void noCostLeavesTheUsageUnchanged() {
        var base = LlmUsage.of(10, 5);
        assertThat(UsageDetails.apply(base, (Object) new WithCost(Optional.empty()))).isSameAs(base);
    }

    @Test
    void theGatewayBillsTheReportedCostInsteadOfThePriceTable() {
        var reported = RouterTestSupport.ok("openai", "hi");
        reported.setUsage(new LlmUsage(1_000_000, 0, 1_000_000, 0, 0, 0, 0.25));
        var plain = RouterTestSupport.ok("openai", "hi");
        plain.setUsage(LlmUsage.of(1_000_000, 0));
        var a = new RouterTestSupport.FakeAdapter("openai").then(() -> reported).then(() -> plain);
        var rig = new RouterTestSupport.Rig().build(a);
        assertThat(rig.gateway.chat(RouterTestSupport.request("openai", "gpt-4o")).getCost()).isEqualTo(0.25);
        Double table = rig.gateway.chat(RouterTestSupport.request("openai", "gpt-4o")).getCost();
        assertThat(table).isNotNull().isGreaterThan(0.25); // gpt-4o: about 2.5 USD per million input tokens
    }
}
