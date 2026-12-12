package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmErrorCode;
import com.llmate.exception.LlmNoDeploymentException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** LiteLLM {@code precall/region.rs}: a request's allowed region keeps only deployments of that region. */
class RegionFilterTest {

    private static LlmateProperties.ModelEntry entry(String model, String region) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setRegion(region);
        return e;
    }

    private DeploymentRegistry registry() {
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(
                entry("m-eu", "eu-west"), entry("m-none", null), entry("m-us", "us-east"))));
        return new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
    }

    @Test
    void theAllowedRegionKeepsOnlyItsDeployments() {
        DeploymentRegistry r = registry();
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-1/m-eu");
        assertThat(r.withAllowedRegion("us-east", () -> r.pick("g", k -> false).orElseThrow().describe()))
                .isEqualTo("g-3/m-us");
        // a deployment without a region is dropped by any allowed region
        assertThat(r.withAllowedRegion("eu-west", () -> r.pick("g", k -> false).orElseThrow().describe()))
                .isEqualTo("g-1/m-eu");
        // the constraint ends with the call: the next pick is unconstrained again
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-1/m-eu");
    }

    @Test
    void noDeploymentInTheRegionIsAnErrorNotAFallbackToTheGroup() {
        DeploymentRegistry r = registry();
        assertThatThrownBy(() -> r.withAllowedRegion("ap-south", () -> r.pick("g", k -> false)))
                .isInstanceOf(LlmNoDeploymentException.class)
                .satisfies(ex -> {
                    assertThat(((LlmNoDeploymentException) ex).getErrorCode()).isEqualTo(LlmErrorCode.LLM_NO_DEPLOYMENT);
                    assertThat(ex.getMessage()).contains("'g'", "allowed_model_region", "3 candidate(s)");
                });
    }

    @Test
    void theRequestOptionIsReadTrimmedAndBlankIsNoConstraint() {
        LlmChatRequest request = new LlmChatRequest();
        assertThat(LlmRouter.allowedRegion(request)).isNull();
        request.setProviderOptions(Map.of("allowed_model_region", " eu-west "));
        assertThat(LlmRouter.allowedRegion(request)).isEqualTo("eu-west");
        request.setProviderOptions(Map.of("allowed_model_region", "  "));
        assertThat(LlmRouter.allowedRegion(request)).isNull();
    }
}
