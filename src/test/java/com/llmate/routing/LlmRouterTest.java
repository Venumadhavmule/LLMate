package com.llmate.routing;

import com.llmate.exception.LlmNoProviderFoundException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRouterTest {

    private static Rig rig(FakeAdapter... a) {
        return new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("gpt-4o-mini");
        }).build(a);
    }

    @Test
    void providerIdsAreCaseInsensitive_regressionForDefectD6() {
        Rig r = rig(new FakeAdapter("openai"));
        assertThat(r.router.resolve(request("OpenAI", "gpt-4o")).describe()).isEqualTo("openai/gpt-4o");
    }

    @Test
    void aliasIsNotHijackedByAutoDetection() {
        Rig r = new Rig().configure(p -> {
            p.getRouting().getAliases().put("gpt-fast", "ollama/llama3.2");
            p.getRouting().setDefaultProvider("openai");
        }).build(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        assertThat(r.router.resolve(request(null, "gpt-fast")).describe()).isEqualTo("ollama/llama3.2");
    }

    @Test
    void autoDetectCanBeSwitchedOff() {
        Rig r = new Rig().configure(p -> {
            p.getRouting().setAutoDetectProvider(false);
            p.getRouting().setDefaultProvider("ollama");
            p.getRouting().setDefaultModel("llama3.2");
        }).build(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        assertThat(r.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("ollama/llama3.2");
    }

    @Test
    void shorthandAndBareProviderId() {
        Rig r = rig(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        assertThat(r.router.resolve(request(null, "ollama/qwen")).describe()).isEqualTo("ollama/qwen");
        assertThat(r.router.resolve(request(null, "ollama")).describe()).isEqualTo("ollama/llama3.2");
    }

    @Test
    void providerWithoutModelUsesTheProviderDefault_andConfigOverridesIt() {
        Rig r = rig(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        assertThat(r.router.resolve(request("ollama", null)).describe()).isEqualTo("ollama/llama3.2");
        r.props.getRouting().getProviderDefaultModels().put("ollama", "qwen2.5");
        assertThat(r.router.resolve(request("ollama", null)).describe()).isEqualTo("ollama/qwen2.5");
    }

    @Test
    void unknownProviderReroutesByDefault_butStrictModeFailsFast() {
        Rig r = rig(new FakeAdapter("openai"));
        assertThat(r.router.resolve(request("groq", "llama")).describe()).isEqualTo("openai/gpt-4o-mini");
        r.props.getRouting().setStrictResolution(true);
        assertThatThrownBy(() -> r.router.resolve(request("groq", "llama")))
                .isInstanceOf(LlmNoProviderFoundException.class);
    }

    @Test
    void resolveTargetHandlesAliasProviderModelAndUnknown() {
        Rig r = rig(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        r.props.getRouting().getAliases().put("local", "ollama/llama3.2");
        assertThat(r.router.resolveTarget("local")).get().extracting(ProviderResolution::describe).isEqualTo("ollama/llama3.2");
        assertThat(r.router.resolveTarget("openai/gpt-4o")).get().extracting(ProviderResolution::describe).isEqualTo("openai/gpt-4o");
        assertThat(r.router.resolveTarget("nope/x")).isEmpty();
        assertThat(r.router.resolveTarget("nothing")).isEmpty();
    }

    @Test
    void aliasConfigResolvesAndHiddenAliasesAreNotListed() {
        Rig r = rig(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        var cfg = new com.llmate.config.LlmateProperties.RoutingConfig.AliasEntry();
        cfg.setTarget("ollama/llama3.2");
        cfg.setHidden(true);
        r.props.getRouting().getAliasConfig().put("secret", cfg);
        r.props.getRouting().getAliases().put("local", "ollama/llama3.2");
        assertThat(r.router.resolveTarget("secret")).get().extracting(ProviderResolution::describe).isEqualTo("ollama/llama3.2");
        assertThat(r.props.getRouting().visibleAliases()).containsOnlyKeys("local");
    }

    @Test
    void explainReportsResolutionAndChains() {
        Rig r = rig(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        r.props.getRouting().getFallbackChains().put("gpt-4o", List.of("ollama/llama3.2"));
        r = r.build(new FakeAdapter("openai"), new FakeAdapter("ollama"));
        var m = r.router.explain(request(null, "gpt-4o"));
        assertThat(m.get("resolved")).isEqualTo("openai/gpt-4o");
        assertThat(m.toString()).contains("ollama/llama3.2");
    }
}
