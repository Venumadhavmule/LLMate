package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmNoDeploymentException;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CandidateFilterTest {

    private static LlmateProperties.ModelEntry entry(String model) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel(model);
        e.setBaseUrl("http://x");
        return e;
    }

    private DeploymentRegistry registry(double random) {
        return registry(random, null, java.util.Map.of());
    }

    private DeploymentRegistry registry(double random, String strategy, java.util.Map<String, String> groupStrategy) {
        LlmateProperties props = new LlmateProperties();
        if (strategy != null) {
            props.getRouting().setStrategy(strategy);
        }
        props.getRouting().getGroupStrategy().putAll(groupStrategy);
        props.setModelList(new ArrayList<>(List.of(entry("m-a"), entry("m-b"))));
        return new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> random);
    }

    @Test
    void filterNarrowsThePoolAndAnEmptyAnswerFailsThePick() {
        DeploymentRegistry r = registry(0.1); // unfiltered, 0.1 picks g-1
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-1/m-a");
        r.setCandidateFilters(List.of((g, c) -> c.stream().filter(d -> d.model().equals("m-b")).toList()));
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-2/m-b");
        r.setCandidateFilters(List.of((g, c) -> List.of()));
        assertThatThrownBy(() -> r.pick("g", k -> false)).isInstanceOf(LlmNoDeploymentException.class)
                .satisfies(ex -> {
                    assertThat(((LlmNoDeploymentException) ex).getErrorCode())
                            .isEqualTo(com.llmate.exception.LlmErrorCode.LLM_NO_DEPLOYMENT);
                    assertThat(ex.getMessage()).contains("'g'", "custom filter", "2 candidate(s)");
                });
    }

    @Test
    void requestAwareFilterSeesTheBatchAndTheRequestSize() {
        DeploymentRegistry r = registry(0.1);
        List<PickContext> seen = new ArrayList<>();
        // keeps only m-b when the batch is larger than 4 inputs (as LiteLLM's request-aware plugins do)
        CandidateFilter bigBatchOnly = new CandidateFilter() {
            @Override
            public List<Deployment> filter(String group, List<Deployment> candidates) {
                throw new AssertionError("the request-aware method must be the one called");
            }

            @Override
            public List<Deployment> filter(PickContext ctx, List<Deployment> candidates) {
                seen.add(ctx);
                return ctx.batchSize() > 4
                        ? candidates.stream().filter(d -> d.model().equals("m-b")).toList()
                        : candidates;
            }
        };
        r.setCandidateFilters(List.of(bigBatchOnly));
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-1/m-a");
        assertThat(r.withBatchSize(8, () -> r.pick("g", k -> false).orElseThrow().describe())).isEqualTo("g-2/m-b");
        assertThat(seen.get(0)).isEqualTo(new PickContext("g", null, 0, 0, 0));
        assertThat(seen.get(1).batchSize()).isEqualTo(8);
        // the request size set by the gateway reaches the filter too
        assertThat(r.withRequestSize(120, 30, () -> r.pick("g", k -> false, null, java.util.Set.of("eu"), java.util.Map.of())
                .orElseThrow()).describe()).isEqualTo("g-1/m-a");
        PickContext sized = seen.get(2);
        assertThat(sized.promptTokens()).isEqualTo(120);
        assertThat(sized.outputTokens()).isEqualTo(30);
        assertThat(sized.tags()).containsExactly("eu");
    }

    @Test
    void customSelectorChoosesTheDeployment() {
        DeploymentRegistry r = registry(0.1, "custom:last", java.util.Map.of());
        assertThatThrownBy(() -> r.pick("g", k -> false)).isInstanceOf(IllegalStateException.class).hasMessageContaining("'last'");
        r.setSelectors(java.util.Map.of("last", (g, c) -> java.util.Optional.of(c.get(c.size() - 1))));
        assertThat(r.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-2/m-b");
        r.setSelectors(java.util.Map.of("last", (g, c) -> java.util.Optional.empty()));
        assertThatThrownBy(() -> r.pick("g", k -> false)).isInstanceOf(LlmNoProviderFoundException.class);
        // per group, the default stays shuffle
        DeploymentRegistry r2 = registry(0.1, null, java.util.Map.of("g", "custom:first"));
        r2.setSelectors(java.util.Map.of("first", (g, c) -> java.util.Optional.of(c.get(0))));
        assertThat(r2.pick("g", k -> false).orElseThrow().describe()).isEqualTo("g-1/m-a");
        assertThat(SelectionStrategy.parse("custom:x")).isEqualTo(SelectionStrategy.CUSTOM);
    }

    @Test
    void builderDefaultsMatchTheShortConstructorAndToBuilderKeepsValues() {
        Deployment a = Deployment.builder("d", "g", "openai", "m").build();
        assertThat(a).isEqualTo(new Deployment("d", "g", "openai", "m", null, null, 1));
        Deployment b = new Deployment("d", "g", "openai", "m", "k", "http://x", 2, 3, 4, 5, 6,
                java.time.Duration.ofSeconds(7), java.util.Set.of("t"));
        assertThat(b.toBuilder().build()).isEqualTo(b);
        assertThat(b.toBuilder().order(9).build().order()).isEqualTo(9);
    }

    @Test
    void reachListsEveryTargetOnceBreadthFirstWithItsFamily() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getFallbackChains().put("a", List.of("b", "c"));
        props.getRouting().getFallbackChains().put("b", List.of("a", "d"));
        props.getRouting().getContextWindowFallbacks().put("a", List.of("big"));
        var hops = new FallbackChains(props).reach("a");
        assertThat(hops.stream().map(h -> h.get("name"))).containsExactly("b", "c", "big", "d");
        assertThat(hops.get(2)).containsEntry("via", "context-window-fallbacks").containsEntry("depth", 1);
        assertThat(hops.get(3)).containsEntry("from", "b").containsEntry("depth", 2);
        assertThat(new FallbackChains(props).reach("zzz")).isEmpty();
    }

    @Test
    void tagRegexMatchesRequestTagsOnTheDeployment() {
        LlmateProperties props = new LlmateProperties();
        var a = entry("m-a");
        var b = entry("m-b");
        b.setTagRegex(List.of("team-.*"));
        props.setModelList(new ArrayList<>(List.of(a, b)));
        DeploymentRegistry r = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.0);
        assertThat(r.pick("g", k -> false, null, java.util.Set.of("team-x")).orElseThrow().describe()).isEqualTo("g-2/m-b");
        assertThat(r.pick("g", k -> false, null, java.util.Set.of("TEAM-y")).orElseThrow().describe()).isEqualTo("g-2/m-b");
        // no regex match: the whole group (never fails on tags alone)
        assertThat(r.pick("g", k -> false, null, java.util.Set.of("other")).orElseThrow().describe()).isEqualTo("g-1/m-a");
        var bad = entry("m-c");
        bad.setTagRegex(List.of("(unclosed"));
        LlmateProperties p2 = new LlmateProperties();
        p2.setModelList(new ArrayList<>(List.of(bad)));
        assertThatThrownBy(() -> new DeploymentRegistry(p2, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.0))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tag-regex");
    }
}
