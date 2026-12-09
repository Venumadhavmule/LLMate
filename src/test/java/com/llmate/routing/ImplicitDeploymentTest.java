package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ImplicitDeploymentTest {

    private LlmRouter router(boolean implicit) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setImplicitDeployments(implicit);
        ProviderRegistry registry = new ProviderRegistry(List.of(new FakeAdapter("openai")));
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(), () -> 0.5);
        return new LlmRouter(registry, props, dr);
    }

    @Test
    void shorthandBecomesAOneDeploymentGroupWithTheSameKey() {
        LlmRouter r = router(true);
        ProviderResolution res = r.resolve(null, "openai/gpt-4o");
        assertThat(res.describe()).isEqualTo("openai/gpt-4o");
        assertThat(res.group()).isEqualTo("openai/gpt-4o");
        assertThat(r.deployments().isGroup("openai/gpt-4o")).isTrue();
        assertThat(r.deployments().deployments("openai/gpt-4o")).hasSize(1);
        // the second call is the group path and gives the same answer
        assertThat(r.resolve(null, "OpenAI/gpt-4o").describe()).isEqualTo("openai/gpt-4o");
    }

    @Test
    void onByDefaultOptOutKeepsThePlainShorthandAndUnknownProviderIsLeftAlone() {
        assertThat(new LlmateProperties().getRouting().isImplicitDeployments()).isTrue();
        assertThat(router(false).resolve(null, "openai/gpt-4o").group()).isNull();
        LlmRouter r = router(true);
        r.deployments().materializeImplicit("nope/x");
        assertThat(r.deployments().isGroup("nope/x")).isFalse();
    }

    @Test
    void explicitProviderAndModelGoThroughTheImplicitDeploymentToo() {
        LlmRouter r = router(true);
        ProviderResolution res = r.resolve("openai", "gpt-4o");
        assertThat(res.describe()).isEqualTo("openai/gpt-4o");
        assertThat(res.group()).isEqualTo("openai/gpt-4o");
        assertThat(r.deployments().isGroup("openai/gpt-4o")).isTrue();
    }

    @Test
    void explicitFormStaysPlainWhenImplicitDeploymentsAreOff() {
        assertThat(router(false).resolve("openai", "gpt-4o").group()).isNull();
    }
}
