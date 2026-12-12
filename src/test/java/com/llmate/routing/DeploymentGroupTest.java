package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatResponse;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeploymentGroupTest {

    /** Factory handing out scripted fakes, one per deployment id. */
    static final class FakeFactory implements ProviderClientFactory {
        final Map<String, FakeAdapter> made = new java.util.LinkedHashMap<>();

        @Override
        public String providerType() {
            return "openai-compatible";
        }

        @Override
        public LlmProviderAdapter create(Deployment d) {
            return made.computeIfAbsent(d.id(), FakeAdapter::new);
        }
    }

    private static LlmateProperties.ModelEntry entry(String name, String model, double weight) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName(name);
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setWeight(weight);
        return e;
    }

    private static final class Setup {
        final LlmateProperties props = new LlmateProperties();
        final FakeFactory factory = new FakeFactory();
        final ProviderRegistry registry = new ProviderRegistry(List.of());
        LlmRouter router;
        com.llmate.gateway.LlmGateway gateway;

        Setup(double random, LlmateProperties.ModelEntry... entries) {
            this(random, "simple-shuffle", entries);
        }

        Setup(double random, String strategy, LlmateProperties.ModelEntry... entries) {
            props.getRouting().setStrategy(strategy);
            props.setModelList(new ArrayList<>(List.of(entries)));
            DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> random);
            router = new LlmRouter(registry, props, dr);
            gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(), new com.llmate.memory.LlmChatMemoryService(),
                    props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        }
    }

    @Test
    void deploymentIdAddressesThatExactDeploymentBypassingSelection() {
        Setup s = new Setup(0.1, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 1));
        // random 0.1 would pick m-a; the id "gpt-4o-2" must force m-b, as "id/model" shorthand or explicit provider
        assertThat(s.router.resolve(null, "gpt-4o-2/m-b").describe()).isEqualTo("gpt-4o-2/m-b");
        assertThat(s.router.resolve("gpt-4o-2", "m-b").describe()).isEqualTo("gpt-4o-2/m-b");
        // bare id (specific_deployment style), case-insensitive
        assertThat(s.router.resolve(null, "GPT-4o-2").describe()).isEqualTo("gpt-4o-2/m-b");
    }

    @Test
    void requestStrategyOverridesTheGroupStrategyForThePrimaryPick() {
        Setup s = new Setup(0.1, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 1));
        s.router.deployments().stats().begin("gpt-4o-1/m-a"); // m-a busy
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-1/m-a"); // shuffle, 0.1
        var req = com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("routing_strategy", "least-busy")).build();
        assertThat(s.router.resolve(req).describe()).isEqualTo("gpt-4o-2/m-b");
        var bad = com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("routing_strategy", "nope")).build();
        assertThatThrownBy(() -> s.router.resolve(bad)).isInstanceOf(com.llmate.exception.LlmException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dryRunExplainsWhyEachDeploymentIsOrNotACandidate() {
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1), b = entry("g", "m-b", 1), c = entry("g", "m-c", 1),
                d = entry("g", "m-d", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        c.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        d.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        c.setOrder(2);
        Setup s = new Setup(0.1, a, b, c, d);
        s.router.setCoolingDownCheck(k -> k.equals("g-2/m-b"));
        var req = com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi")
                .providerOptions(Map.of("tags", List.of("eu"))).build();
        var out = (List<Map<String, String>>) s.router.explain(req).get("candidates");
        Map<String, String> status = new java.util.LinkedHashMap<>();
        out.forEach(m -> status.put(m.get("key"), m.get("status")));
        assertThat(status).containsEntry("g-1/m-a", "eligible").containsEntry("g-2/m-b", "cooldown")
                .containsEntry("g-3/m-c", "lower-order").containsEntry("g-4/m-d", "tag-filtered");
    }

    @Test
    void requestTagsRestrictTheGroupPick() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1), c = entry("gpt-4o", "m-c", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("EU")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        c.setTags(new java.util.LinkedHashSet<>(List.of("default")));
        Setup s = new Setup(0.1, a, b, c);
        java.util.function.Function<Object, String> pick = tags -> s.router.resolve(
                com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                        .providerOptions(Map.of("tags", tags)).build()).describe();
        assertThat(pick.apply(List.of("us"))).isEqualTo("gpt-4o-2/m-b");
        assertThat(pick.apply("eu, x")).isEqualTo("gpt-4o-1/m-a");
        assertThat(pick.apply(List.of("unknown"))).isEqualTo("gpt-4o-3/m-c"); // default-tagged
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-1/m-a"); // no tags: no filter
    }

    @Test
    void tagSyntaxSupportsExclusionAndRequirement() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1), c = entry("gpt-4o", "m-c", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu", "fast")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        c.setTags(new java.util.LinkedHashSet<>(List.of("us", "fast")));
        Setup s = new Setup(0.1, a, b, c);
        java.util.function.Function<String, String> pick = tags -> s.router.resolve(
                com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                        .providerOptions(Map.of("tags", tags)).build()).describe();
        assertThat(pick.apply("!eu")).isEqualTo("gpt-4o-3/m-c");
        assertThat(pick.apply("eu,!fast")).isEqualTo("gpt-4o-2/m-b");
        assertThat(pick.apply("&eu,&fast")).isEqualTo("gpt-4o-1/m-a");
        assertThat(pick.apply("!eu,!us")).isEqualTo("gpt-4o-1/m-a"); // would empty the group: ignored
    }

    @Test
    void tagPrefixWithTrailingStarMatchesTagFamilies() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("team-red")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("team-blue", "eu")));
        Setup s = new Setup(0.1, a, b);
        java.util.function.Function<String, String> pick = tags -> s.router.resolve(
                com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                        .providerOptions(Map.of("tags", tags)).build()).describe();
        assertThat(pick.apply("team-b*")).isEqualTo("gpt-4o-2/m-b");
        assertThat(pick.apply("!team-b*")).isEqualTo("gpt-4o-1/m-a");
        assertThat(pick.apply("&team-*,&eu")).isEqualTo("gpt-4o-2/m-b");
    }

    @Test
    void fallbackTargetsAreResolvedWithTheRequestTags() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        Setup s = new Setup(0.1, a, b);
        assertThat(s.router.resolveTarget("gpt-4o", java.util.Set.of("us")).orElseThrow().describe()).isEqualTo("gpt-4o-2/m-b");
        assertThat(s.router.resolveTarget("gpt-4o", java.util.Set.of()).orElseThrow().describe()).isEqualTo("gpt-4o-1/m-a");
    }

    @Test
    void siblingsMatchingTheTagsComeFirst() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1), c = entry("gpt-4o", "m-c", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        c.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        Setup s = new Setup(0.1, a, b, c);
        ProviderResolution primary = s.router.resolveTarget("gpt-4o", java.util.Set.of("eu")).orElseThrow();
        assertThat(s.router.deployments().siblings(primary, java.util.Set.of("eu")))
                .extracting(ProviderResolution::describe).containsExactly("gpt-4o-3/m-c", "gpt-4o-2/m-b");
        assertThat(s.router.deployments().siblings(primary)).extracting(ProviderResolution::describe)
                .containsExactly("gpt-4o-2/m-b", "gpt-4o-3/m-c");
    }

    @Test
    void listTagsAndDefaultTagsApplyToNonChatResolution() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        Setup s = new Setup(0.1, a, b);
        assertThat(s.router.resolve(null, "gpt-4o", s.router.effectiveTags(List.of(" US ")))).extracting(ProviderResolution::describe)
                .isEqualTo("gpt-4o-2/m-b");
        assertThat(s.router.resolve(null, "gpt-4o", s.router.effectiveTags((List<String>) null)).describe()).isEqualTo("gpt-4o-1/m-a");
        s.props.getRouting().setDefaultTags(List.of("us"));
        assertThat(s.router.resolve(null, "gpt-4o", s.router.effectiveTags((List<String>) null)).describe()).isEqualTo("gpt-4o-2/m-b");
    }

    @Test
    void everyEnabledProviderGetsAnImplicitWildcardDeployment() {
        ProviderRegistry providers = new ProviderRegistry(List.of(new FakeAdapter("openai"), new FakeAdapter("Ollama")));
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(entry("gpt-4o", "m-a", 1))));
        DeploymentRegistry dr = new DeploymentRegistry(props, providers, List.of(new FakeFactory()));
        assertThat(dr.implicitDeployments()).extracting(Deployment::id).containsExactly("ollama", "openai");
        assertThat(dr.implicitDeployments()).allSatisfy(d -> assertThat(d.isWildcard()).isTrue());
        assertThat(dr.implicitDeployments().get(1).group()).isEqualTo("openai/*");
        assertThat(dr.groups()).containsExactly("gpt-4o"); // model-list deployments are not implicit ones
    }

    @Test
    void configuredDefaultTagsApplyWhenRequestHasNone() {
        LlmateProperties.ModelEntry a = entry("gpt-4o", "m-a", 1), b = entry("gpt-4o", "m-b", 1);
        a.setTags(new java.util.LinkedHashSet<>(List.of("eu")));
        b.setTags(new java.util.LinkedHashSet<>(List.of("us")));
        Setup s = new Setup(0.1, a, b);
        s.props.getRouting().setDefaultTags(List.of("US"));
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-2/m-b");
        assertThat(s.router.resolve(com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("tags", "eu")).build()).describe()).isEqualTo("gpt-4o-1/m-a");
    }

    @Test
    void requestWeightsReplaceConfiguredWeights() {
        Setup s = new Setup(0.85, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 1));
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-2/m-b"); // 0.85 of 2
        var req = com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("router_weights", Map.of("GPT-4o-1", 9))).build();
        assertThat(s.router.resolve(req).describe()).isEqualTo("gpt-4o-1/m-a"); // 0.85 of 10
        var bad = com.llmate.model.LlmChatRequest.builder().model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("router_weights", Map.of("gpt-4o-1", "x"))).build();
        assertThatThrownBy(() -> s.router.resolve(bad)).isInstanceOf(com.llmate.exception.LlmException.class);
    }

    @Test
    void unsetWeightFallsBackToRpmThenTpmThenOne() {
        var a = entry("g", "m-a", 1); a.setWeight(null); a.setRpm(100);
        var b = entry("g", "m-b", 1); b.setWeight(null); b.setTpm(300);
        var c = entry("g", "m-c", 1); c.setWeight(null);
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(a, b, c)));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.0);
        assertThat(dr.deployments("g")).extracting(Deployment::weight).containsExactly(100.0, 300.0, 1.0);
    }

    @Test
    void invalidDeploymentsAreSkippedOnlyWhenIgnored() {
        LlmateProperties props = new LlmateProperties();
        LlmateProperties.ModelEntry bad = entry("gpt-4o", "m-bad", 0); // weight must be > 0
        props.setModelList(new ArrayList<>(List.of(bad, entry("gpt-4o", "m-ok", 1))));
        assertThatThrownBy(() -> new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new FakeFactory()), () -> 0.0)).isInstanceOf(IllegalStateException.class);
        props.getRouting().setIgnoreInvalidDeployments(true);
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new FakeFactory()), () -> 0.0);
        assertThat(dr.deployments("gpt-4o")).extracting(Deployment::id).containsExactly("gpt-4o-1");
    }

    @Test
    void groupStrategyOverridesTheRouterDefault() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getGroupStrategy().put("GPT-4o", "least-busy");
        props.setModelList(new ArrayList<>(List.of(entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 1),
                entry("other", "m-c", 1))));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()), List.of(new FakeFactory()),
                () -> 0.0);
        assertThat(dr.strategyOf("gpt-4o")).isEqualTo(SelectionStrategy.LEAST_BUSY);
        assertThat(dr.strategyOf("other")).isEqualTo(SelectionStrategy.SIMPLE_SHUFFLE);
        props.getRouting().getGroupStrategy().put("x", "nope");
        assertThatThrownBy(() -> new DeploymentRegistry(props, new ProviderRegistry(List.of()), List.of(new FakeFactory()),
                () -> 0.0)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void groupResolvesToAWeightedDeploymentAndIdsDefaultToNameIndex() {
        Setup s = new Setup(0.9, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 3));
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-2/m-b"); // 0.9*4=3.6 > 1
        Setup lo = new Setup(0.1, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 3));
        assertThat(lo.router.resolve(request(null, "GPT-4o")).describe()).isEqualTo("gpt-4o-1/m-a");
    }

    @Test
    void orderTiersAreUsedOnlyWhenTheBetterTierFails() {
        LlmateProperties.ModelEntry backup = entry("gpt-4o", "m-b", 1);
        backup.setOrder(2);
        Setup s = new Setup(0.0, backup, entry("gpt-4o", "m-a", 1));
        assertThat(s.router.resolve(request(null, "gpt-4o")).describe()).isEqualTo("gpt-4o-2/m-a");
        s.props.getRouting().getRetry().setNumRetries(0);
        s.factory.made.get("gpt-4o-2").thenFail(new LlmProviderException("gpt-4o-2", "boom", 500));
        s.factory.made.get("gpt-4o-1").thenOk("from-backup");
        assertThat(s.gateway.chat(request(null, "gpt-4o")).getServedBy()).isEqualTo("gpt-4o-1/m-b");
        LlmateProperties.ModelEntry bad = entry("g", "m", 1);
        bad.setOrder(0);
        LlmateProperties p = new LlmateProperties();
        p.setModelList(List.of(bad));
        assertThatThrownBy(() -> new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("order");
    }

    @Test
    void failureFailsOverToTheOtherDeploymentOfTheGroup() {
        Setup s = new Setup(0.0, entry("gpt-4o", "m-a", 1), entry("gpt-4o", "m-b", 1));
        s.props.getRouting().getRetry().setNumRetries(0);
        s.factory.made.get("gpt-4o-1").thenFail(new LlmProviderException("gpt-4o-1", "boom", 500));
        s.factory.made.get("gpt-4o-2").thenOk("from-b");
        LlmChatResponse r = s.gateway.chat(request(null, "gpt-4o"));
        assertThat(r.getServedBy()).isEqualTo("gpt-4o-2/m-b");
        assertThat(r.getAttempted()).containsExactly("gpt-4o-1/m-a", "gpt-4o-2/m-b");
        // the RetryPolicy of Setup was built with the default budget, so the retry goes to the sibling at once
        // (LiteLLM Backoff::Immediate): it counts as a retry, not as a fallback hop
        assertThat(r.getRetries()).isEqualTo(1);
        assertThat(r.getFallbackDepth()).isZero();
    }

    @Test
    void groupNameWinsOverProviderShorthandAndOthersAreUntouched() {
        Setup s = new Setup(0.0, entry("fast", "m", 1));
        assertThat(s.router.deployments().isGroup("FAST")).isTrue();
        assertThat(s.router.deployments().siblings(s.router.resolve(request(null, "fast")))).isEmpty();
    }

    @Test
    void invalidEntriesRefuseToStart() {
        LlmateProperties p = new LlmateProperties();
        LlmateProperties.ModelEntry bad = entry("g", "m", 1);
        bad.setProvider("nope");
        p.setModelList(List.of(bad));
        assertThatThrownBy(() -> new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("unsupported provider");
        p.setModelList(List.of(entry("g", "m", 0)));
        assertThatThrownBy(() -> new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("weight");
    }

    @Test
    void openAiFactoryBuildsAPerDeploymentAdapterWithoutNetwork() {
        Deployment d = new Deployment("oa-eu", "gpt-4o", "openai", "gpt-4o", "k", "http://localhost:1/v1", 1);
        LlmProviderAdapter a = new com.llmate.provider.openai.OpenAiProviderAdapter.Factory().create(d);
        assertThat(a.providerId()).isEqualTo("oa-eu");
        assertThat(a.capabilities()).contains(com.llmate.model.LlmCapability.CHAT,
                com.llmate.model.LlmCapability.EMBEDDINGS, com.llmate.model.LlmCapability.MODERATION,
                com.llmate.model.LlmCapability.AUDIO_TRANSCRIPTION)
                .doesNotContain(com.llmate.model.LlmCapability.IMAGE_GENERATION, com.llmate.model.LlmCapability.AUDIO_TTS);
    }

    @Test
    void anthropicAndMistralFactoriesBuildPerDeploymentAdapters() {
        Deployment a = new Deployment("claude-1", "smart", "anthropic", "claude-sonnet-5-5", "k", "http://localhost:1", 1);
        Deployment m = new Deployment("mistral-1", "eu", "mistral", "mistral-small-latest", "k", "http://localhost:1", 1);
        assertThat(new com.llmate.provider.anthropic.AnthropicProviderAdapter.Factory().create(a).providerId())
                .isEqualTo("claude-1");
        assertThat(new com.llmate.provider.mistral.MistralProviderAdapter.Factory().create(m).providerId())
                .isEqualTo("mistral-1");
    }

    @Test
    void ollamaFactoryBuildsADeploymentWithoutKey() {
        Deployment d = new Deployment("ollama-1", "local", "ollama", "llama3.2", null, "http://localhost:1", 1);
        LlmProviderAdapter a = new com.llmate.provider.ollama.OllamaProviderAdapter.Factory().create(d);
        assertThat(a.providerId()).isEqualTo("ollama-1");
        assertThat(a.capabilities()).contains(com.llmate.model.LlmCapability.EMBEDDINGS);
    }

    private static Setup withStrategy(String strategy, LlmateProperties.ModelEntry... entries) {
        return new Setup(0.0, strategy, entries);
    }

    @Test
    void leastBusyAvoidsTheDeploymentWithRequestsInFlight() {
        Setup s = withStrategy("least-busy", entry("g", "m-a", 1), entry("g", "m-b", 1));
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-1/m-a"); // tie: first
        s.router.deployments().stats().begin("g-1/m-a");
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
        s.router.deployments().stats().end("g-1/m-a", -1);
        assertThat(s.router.deployments().stats().inFlight("g-1/m-a")).isZero();
    }

    @Test
    void siblingsFollowTheGroupStrategyWithinATier() {
        Setup s = withStrategy("least-busy", entry("g", "m-a", 1), entry("g", "m-b", 1), entry("g", "m-c", 1));
        var dr = s.router.deployments();
        dr.stats().begin("g-2/m-b");
        var primary = dr.byId("g-1").orElseThrow();
        assertThat(dr.siblings(primary).stream().map(r -> r.resolvedProvider()).toList()).containsExactly("g-3", "g-2");
    }

    @Test
    void latencyStrategyTriesUnmeasuredFirstThenTheFastest() {
        Setup s = withStrategy("latency-based-routing", entry("g", "m-a", 1), entry("g", "m-b", 1));
        var st = s.router.deployments().stats();
        st.end("g-1/m-a", 500);
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b"); // unmeasured
        st.end("g-2/m-b", 900);
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-1/m-a"); // faster
        assertThat(st.latency("g-1/m-a")).isEqualTo(500.0);
    }

    @Test
    void maxSamplesAveragesTheLastNLatencies() {
        var st = new DeploymentStats(() -> 0L);
        st.setMaxSamples(2);
        st.end("k", 100);
        st.end("k", 300);
        assertThat(st.latency("k")).isEqualTo(200.0);
        st.end("k", 500); // window of 2: 100 drops out
        assertThat(st.latency("k")).isEqualTo(400.0);
        st.setMaxSamples(0); // back to the moving average (default)
        assertThat(st.latency("k")).isEqualTo(-1.0);
    }

    @Test
    void maxSamplesMustBeAWholeNumberAboveZero() {
        for (double bad : new double[] {0, 1.5, -2}) {
            Setup s = withStrategy("latency-based-routing", entry("g", "m-a", 1));
            s.props.getRouting().getStrategyArgs().put("max-samples", bad);
            assertThatThrownBy(() -> new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(s.factory)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("max-samples");
        }
    }

    @Test
    void latencyBufferKeepsNearlyAsFastDeploymentsEligible() {
        for (double buffer : new double[] {0, 0.2}) {
            Setup s = new Setup(0.99, "latency-based-routing",
                    entry("g", "m-a", 1), entry("g", "m-b", 1), entry("g", "m-c", 1));
            s.props.getRouting().getStrategyArgs().put("latency-buffer", buffer);
            s.props.getModelList().forEach(e -> e.setId(null));
            var dr = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(s.factory), () -> 0.99);
            var st = dr.stats();
            st.end("g-1/m-a", 500);
            st.end("g-2/m-b", 550);
            st.end("g-3/m-c", 900);
            var r = new LlmRouter(new ProviderRegistry(List.of()), s.props, dr);
            assertThat(r.resolve(request(null, "g")).describe()).isEqualTo(buffer == 0 ? "g-1/m-a" : "g-2/m-b");
        }
    }

    @Test
    void endpointsCanDefaultFromTheCatalogueMode() {
        for (boolean on : new boolean[] {false, true}) {
            var emb = entry("e", "text-embedding-3-small", 1);
            Setup s = new Setup(0.0, emb);
            s.props.getRouting().setEndpointsFromCatalog(on);
            var dr = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()));
            assertThat(dr.serves("e-1", com.llmate.model.LlmCapability.CHAT)).isEqualTo(!on);
            assertThat(dr.serves("e-1", com.llmate.model.LlmCapability.EMBEDDINGS)).isTrue();
        }
    }

    @Test
    void supportedEndpointsRestrictWhatADeploymentServes() {
        var a = entry("g", "m-a", 1);
        a.setSupportedEndpoints(new java.util.LinkedHashSet<>(List.of("chat")));
        var b = entry("g", "m-b", 1);
        Setup s = new Setup(0.0, a, b);
        var dr = s.router.deployments();
        assertThat(dr.serves("g-1", com.llmate.model.LlmCapability.CHAT)).isTrue();
        assertThat(dr.serves("g-1", com.llmate.model.LlmCapability.STREAMING)).isTrue();
        assertThat(dr.serves("g-1", com.llmate.model.LlmCapability.EMBEDDINGS)).isFalse();
        assertThat(dr.serves("g-2", com.llmate.model.LlmCapability.EMBEDDINGS)).isTrue();
        // chat never lands on the embeddings-only deployment, even when selection would pick it
        var emb = entry("e", "m-e", 1);
        emb.setSupportedEndpoints(new java.util.LinkedHashSet<>(List.of("embeddings")));
        Setup s2 = new Setup(0.0, emb, entry("e", "m-c", 1));
        assertThat(s2.router.resolve(request(null, "e")).describe()).isEqualTo("e-2/m-c");
        var bad = entry("h", "m", 1);
        bad.setSupportedEndpoints(new java.util.LinkedHashSet<>(List.of("nope")));
        LlmateProperties p = new LlmateProperties();
        p.setModelList(List.of(bad));
        assertThatThrownBy(() -> new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("supported-endpoints");
    }

    @Test
    void routingGroupUnitesMemberGroupsAndPriorityModeOrdersThem() {
        var rg = new LlmateProperties.RoutingConfig.RoutingGroup();
        rg.setName("all");
        rg.setMembers(List.of("slow", "fast"));
        Setup s = new Setup(0.99, entry("fast", "m-f", 1), entry("slow", "m-s", 1));
        // routing group declared after construction needs a rebuild
        s.props.getModelList().forEach(e -> e.setId(null));
        s.props.getRouting().setRoutingGroups(List.of(rg));
        var dr = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.99);
        assertThat(dr.deployments("all")).hasSize(2);
        // no priority mode: weighted random over both (0.99 picks the last)
        assertThat(dr.pick("all", k -> false).orElseThrow().describe()).isEqualTo("fast-1/m-f");
        rg.setPriorityMode(true);
        s.props.getModelList().forEach(e -> e.setId(null));
        var dr2 = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.99);
        // first listed member (slow) is priority 1 and wins whatever the random value
        assertThat(dr2.pick("all", k -> false).orElseThrow().describe()).isEqualTo("slow-1/m-s");
        assertThat(dr2.deployments("all")).extracting(Deployment::order).containsExactly(1, 2);
        rg.setMembers(List.of("nope"));
        assertThatThrownBy(() -> new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("unknown member");
    }

    @Test
    void memberPrioritiesSetTheOrderOfEachMemberWithoutPriorityMode() {
        var rg = new LlmateProperties.RoutingConfig.RoutingGroup();
        rg.setName("all");
        rg.setMembers(List.of("slow", "fast"));
        // the list puts "slow" first, but the explicit priority makes "fast" the first tier
        rg.setMemberPriorities(Map.of("fast", 1, "slow", 2));
        Setup s = new Setup(0.99, entry("fast", "m-f", 1), entry("slow", "m-s", 1));
        s.props.getModelList().forEach(e -> e.setId(null));
        s.props.getRouting().setRoutingGroups(List.of(rg));
        var dr = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.99);
        assertThat(dr.deployments("all")).extracting(Deployment::order).containsExactly(2, 1);
        assertThat(dr.pick("all", k -> false).orElseThrow().describe()).isEqualTo("fast-1/m-f");

        // a listed priority wins over the list position in priority mode too; the unlisted member follows it
        rg.setPriorityMode(true);
        rg.setMemberPriorities(Map.of("fast", 5));
        var dr2 = new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.99);
        assertThat(dr2.deployments("all")).extracting(Deployment::order).containsExactly(1, 5);
    }

    @Test
    void memberPrioritiesMustNameAMemberAndBeAWholeNumber() {
        for (Map<String, Integer> bad : List.of(Map.of("stranger", 1), Map.of("fast", 0))) {
            var rg = new LlmateProperties.RoutingConfig.RoutingGroup();
            rg.setName("all");
            rg.setMembers(List.of("slow", "fast"));
            rg.setMemberPriorities(bad);
            Setup s = new Setup(0.99, entry("fast", "m-f", 1), entry("slow", "m-s", 1));
            s.props.getModelList().forEach(e -> e.setId(null));
            s.props.getRouting().setRoutingGroups(List.of(rg));
            assertThatThrownBy(() -> new DeploymentRegistry(s.props, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.99))
                    .hasMessageContaining("member-priorities");
        }
    }

    @Test
    void cacheOnlyDeploymentPricesOverlayTheCatalogueBasePrice() {
        // catalogue: anthropic/claude-haiku-4-5 = in 1.0, out 5.0, cache read 0.1, cache write 1.25 per million
        var plain = entry("h", "m-h", 1);
        plain.setModelInfoKey("anthropic/claude-haiku-4-5");
        var cached = entry("h", "m-c", 1);
        cached.setModelInfoKey("anthropic/claude-haiku-4-5");
        cached.setCacheReadCostPerMillion(0.05);
        var s = new Setup(0.0, plain, cached);
        var p = s.router.resolve(null, "h-2/m-c");
        var prices = s.router.deployments().price(p).orElseThrow();
        assertThat(prices[0]).isEqualTo(1.0);
        assertThat(prices[1]).isEqualTo(5.0);
        assertThat(prices[2]).isEqualTo(0.05);
        assertThat(prices[3]).isEqualTo(1.25);
        assertThat(s.router.deployments().priceSource(s.router.deployments().deployments("h").get(1))).isEqualTo("deployment");
        // no cache override: the catalogue prices are unchanged
        var same = s.router.deployments().price(s.router.resolve(null, "h-1/m-h")).orElseThrow();
        assertThat(same[2]).isEqualTo(0.1);
    }

    @Test
    void cacheOnlyPriceWithoutAnyBasePriceStaysUnpriced() {
        var e = entry("h", "m-x", 1);
        e.setCacheReadCostPerMillion(0.05);
        var s = new Setup(0.0, e);
        assertThat(s.router.deployments().price(s.router.resolve(null, "h-1/m-x"))).isEmpty();
    }

    @Test
    void crossGroupCollisionCheckRejectsTheSameUpstreamWithDifferentLimits() {
        LlmateProperties p = new LlmateProperties();
        var a = entry("g1", "m", 1);
        var b = entry("g2", "m", 1);
        b.setRpm(10);
        p.setModelList(new ArrayList<>(List.of(a, b)));
        new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())); // only a WARN
        p.getRouting().setCrossGroupCollisionCheck(true);
        p.getModelList().forEach(e -> e.setId(null));
        assertThatThrownBy(() -> new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())))
                .hasMessageContaining("different rpm");
        b.setRpm(0);
        p.getModelList().forEach(e -> e.setId(null));
        new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory())); // same limits: fine
    }

    @Test
    void weightedFailoverReordersSiblingsByWeightWithinATier() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().setWeightedFailover(true);
        p.setModelList(new ArrayList<>(List.of(entry("g", "m-a", 1), entry("g", "m-b", 1), entry("g", "m-c", 8))));
        var dr = new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.9);
        var primary = dr.deployments("g").isEmpty() ? null : dr.byId("g-1").orElseThrow();
        // remaining weights b=1, c=8: random 0.9 lands on c first
        assertThat(dr.siblings(primary).stream().map(r -> r.resolvedProvider()).toList()).containsExactly("g-3", "g-2");
        p.getRouting().setWeightedFailover(false);
        p.getModelList().forEach(e -> e.setId(null));
        var dr2 = new DeploymentRegistry(p, new ProviderRegistry(List.of()), List.of(new FakeFactory()), () -> 0.9);
        assertThat(dr2.siblings(dr2.byId("g-1").orElseThrow()).stream().map(r -> r.resolvedProvider()).toList())
                .containsExactly("g-2", "g-3");
    }

    @Test
    void priceSourceTellsDeploymentFromCatalogue() {
        var a = entry("g", "m-a", 1);
        a.setCostPerMillionTokens(2.0);
        Setup s = new Setup(0.0, a, entry("g", "no-such-model-xyz", 1));
        var dr = s.router.deployments();
        assertThat(dr.priceSource(dr.deployments("g").get(0))).isEqualTo("deployment");
        assertThat(dr.priceSource(dr.deployments("g").get(1))).isNull();
    }

    @Test
    void gatewayCountsInFlightAndRecordsLatencyOfADeployment() {
        Setup s = withStrategy("least-busy", entry("g", "m-a", 1));
        s.factory.made.get("g-1").thenOk("x");
        s.gateway.chat(request(null, "g"));
        assertThat(s.router.deployments().stats().inFlight("g-1/m-a")).isZero();
        assertThat(s.router.deployments().stats().latency("g-1/m-a")).isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void unknownStrategyRefusesToStart() {
        assertThatThrownBy(() -> SelectionStrategy.parse("nope")).hasMessageContaining("supported");
    }

    @Test
    void streamingCountsInFlightUntilTheStreamEnds() {
        Setup s = withStrategy("least-busy", entry("g", "m-a", 1));
        s.factory.made.get("g-1").thenStream(() -> RouterTestSupport.tokens("g-1", "a", "b"));
        s.gateway.chatStream(request(null, "g")).collectList().block(java.time.Duration.ofSeconds(5));
        assertThat(s.router.deployments().stats().inFlight("g-1/m-a")).isZero();
        assertThat(s.router.deployments().stats().latency("g-1/m-a")).isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void maxParallelRequestsSkipsASaturatedDeploymentUnlessAllAre() {
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1);
        a.setMaxParallelRequests(1);
        Setup s = new Setup(0.0, a, entry("g", "m-b", 1));
        var st = s.router.deployments().stats();
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-1/m-a");
        st.begin("g-1/m-a");
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
        LlmateProperties.ModelEntry only = entry("h", "m", 1);
        only.setMaxParallelRequests(1);
        Setup t = new Setup(0.0, only);
        t.router.deployments().stats().begin("h-1/m");
        assertThat(t.router.resolve(request(null, "h")).describe()).isEqualTo("h-1/m"); // safety net
    }

    @Test
    void reservationCountsAtOnceThenSettlesToTheRealUsageOrIsRefunded() {
        DeploymentStats st = new DeploymentStats();
        var r1 = st.reserveTokens("k", 500);
        assertThat(st.tokensLastMinute("k")).isEqualTo(500);
        r1.settle(120);
        r1.settle(0); // only the first settle counts
        assertThat(st.tokensLastMinute("k")).isEqualTo(120);
        var r2 = st.reserveTokens("k", 300);
        r2.settle(0);
        assertThat(st.tokensLastMinute("k")).isEqualTo(120);
    }

    @Test
    void cappedDeploymentKeepsTheRealUsageAfterACallAndRefundsAFailedOne() {
        LlmateProperties.ModelEntry e = entry("h", "m", 1);
        e.setTpm(10_000);
        Setup t = new Setup(0.0, e);
        t.props.getRouting().setHardLimits(true);
        t.props.getRouting().getRetry().setNumRetries(0);
        var stats = t.router.deployments().stats();
        t.factory.made.get("h-1").thenOk("x"); // usage 1 + 1
        t.gateway.chat(request(null, "h"));
        assertThat(stats.tokensLastMinute("h-1/m")).isEqualTo(2);
        t.factory.made.get("h-1").script.clear(); // the last scripted answer is sticky: replace it by a failure
        t.factory.made.get("h-1").thenFail(new com.llmate.exception.LlmProviderException("h-1", "boom", 500));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> t.gateway.chat(request(null, "h")))
                .isInstanceOf(RuntimeException.class);
        assertThat(stats.tokensLastMinute("h-1/m")).isEqualTo(2);
    }

    @Test
    void hardLimitsRefuseALoneSaturatedDeployment() {
        LlmateProperties.ModelEntry only = entry("h", "m", 1);
        only.setMaxParallelRequests(1);
        Setup t = new Setup(0.0, only);
        t.factory.made.get("h-1").thenOk("x");
        t.router.deployments().stats().begin("h-1/m");
        assertThat(t.gateway.chat(request(null, "h")).getServedBy()).isEqualTo("h-1/m"); // soft: still called
        t.props.getRouting().setHardLimits(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> t.gateway.chat(request(null, "h")))
                .isInstanceOf(com.llmate.exception.LlmRateLimitException.class);
    }

    @Test
    void hardLimitsAlsoApplyToNonChatCalls() {
        var embedder = new NonChatCallLoopTest.OpAdapter("h-1", 0, com.llmate.model.LlmCapability.EMBEDDINGS);
        LlmateProperties.ModelEntry only = entry("h", "m", 1);
        only.setMaxParallelRequests(1);
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(only)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        ProviderClientFactory f = new ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public LlmProviderAdapter create(Deployment d) { return embedder; }
        };
        LlmRouter router = new LlmRouter(registry, props, new DeploymentRegistry(props, registry, List.of(f), () -> 0.0));
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props), RoutingMetrics.none(),
                d -> { }, () -> 0.0);
        props.getRouting().setHardLimits(true);
        router.deployments().stats().begin("h-1/m");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.embed(
                com.llmate.model.LlmEmbeddingRequest.single(null, "h", "hi")))
                .isInstanceOf(com.llmate.exception.LlmRateLimitException.class);
    }

    @Test
    void rpmAndTpmAreSoftPerMinuteCapsOverASlidingWindow() {
        long[] now = { 1_000_000 };
        var st = new DeploymentStats(() -> now[0]);
        st.begin("k");
        st.begin("k");
        st.addTokens("k", 700);
        assertThat(st.requestsLastMinute("k")).isEqualTo(2);
        assertThat(st.tokensLastMinute("k")).isEqualTo(700);
        now[0] += 60_001;
        assertThat(st.requestsLastMinute("k")).isZero();
        assertThat(st.tokensLastMinute("k")).isZero();

        LlmateProperties.ModelEntry a = entry("g", "m-a", 1);
        a.setRpm(1);
        Setup s = new Setup(0.0, a, entry("g", "m-b", 1));
        s.router.deployments().stats().begin("g-1/m-a");
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
        LlmateProperties.ModelEntry t = entry("h", "m-a", 1);
        t.setTpm(100);
        Setup u = new Setup(0.0, t, entry("h", "m-b", 1));
        u.router.deployments().stats().addTokens("h-1/m-a", 100);
        assertThat(u.router.resolve(request(null, "h")).describe()).isEqualTo("h-2/m-b");
    }

    @Test
    void usageStrategyPicksFewestTokensThenFewestRequests() {
        Setup s = withStrategy("usage-based-routing", entry("g", "m-a", 1), entry("g", "m-b", 1));
        var st = s.router.deployments().stats();
        st.addTokens("g-1/m-a", 500);
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
        st.addTokens("g-2/m-b", 500);
        st.begin("g-1/m-a");
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b"); // tie on tokens, fewer requests
    }

    @Test
    void costStrategyPicksTheCheapestAndUnpricedComeLast() {
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1), b = entry("g", "m-b", 1), c = entry("g", "m-c", 1);
        a.setCostPerMillionTokens(5.0);
        b.setCostPerMillionTokens(0.5);
        Setup s = withStrategy("cost-based-routing", a, b, c);
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
        LlmateProperties.ModelEntry u1 = entry("h", "m-a", 1), u2 = entry("h", "m-b", 1);
        u2.setCostPerMillionTokens(9.0);
        assertThat(withStrategy("cost-based-routing", u1, u2).router.resolve(request(null, "h")).describe()).isEqualTo("h-2/m-b");
    }

    @Test
    void costStrategyUsesSeparateInputAndOutputPrices() {
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1), b = entry("g", "m-b", 1);
        a.setInputCostPerMillion(10.0);
        a.setOutputCostPerMillion(30.0);   // mean 20
        b.setInputCostPerMillion(1.0);
        b.setOutputCostPerMillion(5.0);    // mean 3
        Setup s = withStrategy("cost-based-routing", a, b);
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/m-b");
    }

    @Test
    void costStrategyWeighsPricesByThePromptSizeAndTheExpectedOutput() {
        // a: cheap input, dear output; b: the opposite. The mean is equal (20), so only the request size can decide.
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1), b = entry("g", "m-b", 1);
        a.setInputCostPerMillion(1.0);
        a.setOutputCostPerMillion(39.0);
        b.setInputCostPerMillion(39.0);
        b.setOutputCostPerMillion(1.0);
        Setup s = withStrategy("cost-based-routing", a, b);
        var longPrompt = com.llmate.model.LlmChatRequest.builder().model("g").userMessage("x".repeat(40_000)).maxTokens(100).build();
        assertThat(s.router.resolve(longPrompt).describe()).isEqualTo("g-1/m-a");
        var longAnswer = com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi").maxTokens(8000).build();
        assertThat(s.router.resolve(longAnswer).describe()).isEqualTo("g-2/m-b");
    }

    @Test
    void sessionAffinityKeepsADeploymentUntilItCoolsOrExpires() {
        // a stateful random: the first pick is m-b, later picks would be m-a
        double[] r = {0.9};
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityEnabled(true);
        props.getRouting().setAffinityTtl(java.time.Duration.ofSeconds(60));
        props.setModelList(new ArrayList<>(List.of(entry("g", "m-a", 1), entry("g", "m-b", 1))));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(new FakeFactory()), () -> r[0]);
        long[] now = {1000};
        dr.clock = () -> now[0];
        LlmRouter router = new LlmRouter(registry, props, dr);
        java.util.function.Function<String, String> pick = sid -> router.resolve(
                com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi")
                        .providerOptions(sid == null ? Map.of() : Map.of("session_id", sid)).build()).describe();
        assertThat(pick.apply("s1")).isEqualTo("g-2/m-b");
        r[0] = 0.1;
        assertThat(pick.apply("s1")).isEqualTo("g-2/m-b");   // pinned
        assertThat(pick.apply("s2")).isEqualTo("g-1/m-a");   // another session, fresh pick
        assertThat(pick.apply(null)).isEqualTo("g-1/m-a");   // no session: no pin
        // re-pin after a failover served by m-a
        router.rePin(com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi")
                .providerOptions(Map.of("session_id", "s1")).build(), router.resolve(null, "g")); // r = 0.1: a group pick of m-a
        r[0] = 0.9;
        assertThat(pick.apply("s1")).isEqualTo("g-1/m-a");
        now[0] += 61_000;                                      // expired
        assertThat(pick.apply("s1")).isEqualTo("g-2/m-b");
    }

    @Test
    void sessionPinsAreSharedBetweenInstancesThroughTheStore() {
        var store = new com.llmate.store.InMemorySharedStore(System::currentTimeMillis);
        double[] r = {0.9};
        LlmRouter[] routers = new LlmRouter[2];
        for (int i = 0; i < 2; i++) {
            LlmateProperties props = new LlmateProperties();
            props.getRouting().setAffinityEnabled(true);
            props.getRouting().setAffinityTtl(java.time.Duration.ofSeconds(60));
            props.setModelList(new ArrayList<>(List.of(entry("g", "m-a", 1), entry("g", "m-b", 1))));
            ProviderRegistry registry = new ProviderRegistry(List.of());
            DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(new FakeFactory()), () -> r[0]);
            dr.useSharedPins(store);
            routers[i] = new LlmRouter(registry, props, dr);
        }
        com.llmate.model.LlmChatRequest req = com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi")
                .providerOptions(Map.of("session_id", "s1")).build();
        assertThat(routers[0].resolve(req).describe()).isEqualTo("g-2/m-b");
        assertThat(store.get("deployment_affinity:v1:session:g:unscoped:s1")).contains("g-2/m-b");
        r[0] = 0.1;                                            // instance B alone would pick m-a
        assertThat(routers[1].resolve(req).describe()).isEqualTo("g-2/m-b");
    }

    @Test
    void aSaturatedPinnedDeploymentIsNotReused() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityEnabled(true);
        LlmateProperties.ModelEntry a = entry("g", "m-a", 1), b = entry("g", "m-b", 1);
        a.setMaxParallelRequests(1);
        props.setModelList(new ArrayList<>(List.of(a, b)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        double[] r = {0.1};
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(new FakeFactory()), () -> r[0]);
        LlmRouter router = new LlmRouter(registry, props, dr);
        com.llmate.model.LlmChatRequest req = com.llmate.model.LlmChatRequest.builder().model("g").userMessage("hi")
                .providerOptions(Map.of("session_id", "s")).build();
        assertThat(router.resolve(req).describe()).isEqualTo("g-1/m-a");
        dr.stats().begin("g-1/m-a");           // m-a is now at its parallel cap
        r[0] = 0.9;
        assertThat(router.resolve(req).describe()).isEqualTo("g-2/m-b");
    }

    @Test
    void complexityRouterRewritesOnlyTheTriggerModel() {
        Setup s = new Setup(0.1, entry("fast", "m-a", 1), entry("big", "m-b", 1));
        var routing = s.props.getRouting();
        routing.setComplexityEnabled(true);
        routing.getComplexityTiers().put("simple", "fast");
        routing.getComplexityTiers().put("complex", "big");
        routing.getComplexityTiers().put("reasoning", "big");
        var hello = com.llmate.model.LlmChatRequest.builder().model("auto").userMessage("hello").build();
        assertThat(s.router.preRoute(hello).getModel()).isEqualTo("fast");
        assertThat(s.router.preRoute(hello).getComplexityTier()).isEqualTo("simple");
        var hard = com.llmate.model.LlmChatRequest.builder().model("AUTO")
                .userMessage("Prove step by step, derive the general case, analyze the trade-off and the architecture ```def f(): pass```").build();
        assertThat(s.router.preRoute(hard).getModel()).isEqualTo("big");
        var other = com.llmate.model.LlmChatRequest.builder().model("big").userMessage("hello").build();
        assertThat(s.router.preRoute(other)).isSameAs(other);
        assertThat(other.getComplexityTier()).isNull();
        routing.setComplexityEnabled(false);
        assertThat(s.router.preRoute(hello)).isSameAs(hello);
    }

    @Test
    void complexityKeywordsAndWeightsAreConfigurable() {
        var text = "please kubernetes this";
        assertThat(ComplexityRouter.classify(text)).isEqualTo(ComplexityRouter.Tier.SIMPLE);
        var sc = new ComplexityRouter.Scoring(java.util.Map.of("reasoning", List.of("Kubernetes")), java.util.Map.of("reasoning", 9));
        assertThat(ComplexityRouter.classify(text, java.util.Map.of(), java.util.Map.of(), sc)).isEqualTo(ComplexityRouter.Tier.REASONING);
        // an empty list keeps the built-in keywords
        var empty = new ComplexityRouter.Scoring(java.util.Map.of("reasoning", List.of()), java.util.Map.of());
        assertThat(ComplexityRouter.classify("prove it step by step please, analyze " + "x".repeat(200), java.util.Map.of(), java.util.Map.of(), empty))
                .isNotEqualTo(ComplexityRouter.Tier.SIMPLE);
    }

    @Test
    void complexityLlmClassifierOverridesAndFallsBackToTheHeuristic() {
        Setup s = new Setup(0.1, entry("fast", "m-a", 1), entry("big", "m-b", 1));
        var routing = s.props.getRouting();
        routing.setComplexityEnabled(true);
        routing.getComplexityTiers().put("simple", "fast");
        routing.getComplexityTiers().put("complex", "big");
        var hello = com.llmate.model.LlmChatRequest.builder().model("auto").userMessage("hello").build();
        s.router.setComplexityClassifier(p -> "Complex.");
        assertThat(s.router.preRoute(hello).getModel()).isEqualTo("fast"); // classifier=heuristic: not used
        routing.setComplexityClassifier("llm");
        assertThat(s.router.preRoute(hello).getModel()).isEqualTo("big");
        s.router.setComplexityClassifier(p -> { throw new IllegalStateException("down"); });
        assertThat(s.router.preRoute(hello).getModel()).isEqualTo("fast");
        s.router.setComplexityClassifier(p -> "no idea");
        assertThat(s.router.preRoute(hello).getModel()).isEqualTo("fast");
        assertThat(ComplexityRouter.parseTier("It is MEDIUM")).isEqualTo(ComplexityRouter.Tier.MEDIUM);
    }

    @Test
    void preRoutingHooksRunBeforeTheComplexityRouter() {
        Setup s = new Setup(0.1, entry("fast", "m-a", 1), entry("big", "m-b", 1));
        s.props.getRouting().setComplexityEnabled(true);
        s.props.getRouting().getComplexityTiers().put("simple", "fast");
        s.router.setPreRoutingHooks(List.of(r -> r.getModel().equals("auto") && ComplexityRouter.lastUserText(r).contains("VIP")
                ? java.util.Optional.of("big") : java.util.Optional.empty()));
        assertThat(s.router.preRoute(com.llmate.model.LlmChatRequest.builder().model("auto").userMessage("VIP hello").build()).getModel())
                .isEqualTo("big");
        assertThat(s.router.preRoute(com.llmate.model.LlmChatRequest.builder().model("auto").userMessage("hello").build()).getModel())
                .isEqualTo("fast");
        assertThat(s.router.preRoute(com.llmate.model.LlmChatRequest.builder().provider("openai").model("auto").userMessage("VIP").build()).getModel())
                .isEqualTo("auto");
    }

    @Test
    void costStrategyFallsBackToTheCatalogPrice() {
        // no configured price: gpt-4o-mini is far cheaper than gpt-4o in the bundled catalog
        Setup s = withStrategy("cost-based-routing", entry("g", "gpt-4o", 1), entry("g", "gpt-4o-mini", 1));
        assertThat(s.router.resolve(request(null, "g")).describe()).isEqualTo("g-2/gpt-4o-mini");
    }

    @Test
    void remainingBudgetOfADeploymentShrinksWithUsage() {
        var e = entry("g", "m-a", 1);
        e.setRpm(10);
        e.setTpm(1000);
        Setup s = withStrategy("simple-shuffle", e, entry("g", "m-b", 1));
        var dr = s.router.deployments();
        var a = dr.deployments("g").get(0);
        assertThat(dr.remaining(a)).startsWith(10L, 1000L);
        dr.stats().begin("g-1/m-a");
        dr.stats().addTokens("g-1/m-a", 250);
        assertThat(dr.remaining(a)).startsWith(9L, 750L);
        assertThat(dr.remaining(dr.deployments("g").get(1))).startsWith(-1L, -1L); // no caps configured
    }
}
