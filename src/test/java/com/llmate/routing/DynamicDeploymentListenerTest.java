package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Groups created on demand (implicit shorthand, wildcard pattern) announce their deployments to the gateway. */
class DynamicDeploymentListenerTest {

    private static DeploymentRegistry registry(LlmateProperties props) {
        ProviderRegistry providers = new ProviderRegistry(List.of(new FakeAdapter("openai")));
        return new DeploymentRegistry(props, providers, List.of(), () -> 0.5);
    }

    @Test
    void implicitShorthandAnnouncesItsOneDeployment() {
        var props = new LlmateProperties();
        var dr = registry(props);
        List<Deployment> seen = new ArrayList<>();
        dr.onDynamicDeployment(seen::add);
        assertThat(dr.materializeImplicit("openai/gpt-4o")).isTrue();
        assertThat(seen).extracting(Deployment::group).containsExactly("openai/gpt-4o");
        assertThat(seen.get(0).model()).isEqualTo("gpt-4o");
    }

    @Test
    void wildcardPatternAnnouncesTheCreatedGroupWithItsCooldown() {
        var props = new LlmateProperties();
        var e = new LlmateProperties.ModelEntry();
        e.setName("openai/*");
        e.setProvider("openai-compatible");
        e.setModel("*");
        e.setBaseUrl("http://127.0.0.1:1");
        e.setApiKey("k");
        e.setCooldownTime(Duration.ofSeconds(7));
        props.setModelList(new ArrayList<>(List.of(e)));
        var dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter.Factory()), () -> 0.5);
        List<Deployment> seen = new ArrayList<>();
        dr.onDynamicDeployment(seen::add);
        assertThat(dr.isGroup("openai/gpt-x")).isTrue();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).group()).isEqualTo("openai/gpt-x");
        assertThat(seen.get(0).cooldownTime()).isEqualTo(Duration.ofSeconds(7));
    }
}
