package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmNoProviderFoundException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Each stage of the pick pipeline on its own, with fake functions (round 266). */
class CandidatePipelineTest {

    private static DeploymentRegistry.Entry entry(String id, int order) {
        return new DeploymentRegistry.Entry(new Deployment(id, "g", "openai", "m", null, null, 1.0, order, 0, 0, 0, null),
                new ProviderResolution(null, id, "m"));
    }

    private static List<String> ids(List<DeploymentRegistry.Entry> es) {
        return es.stream().map(e -> e.deployment().id()).toList();
    }

    private static CandidatePipeline.PickRequest req(Set<String> tags, java.util.function.Predicate<String> cooling) {
        return new CandidatePipeline.PickRequest("g", tags, cooling, SelectionStrategy.SIMPLE_SHUFFLE);
    }

    private final List<DeploymentRegistry.Entry> pool = List.of(entry("a", 1), entry("b", 1), entry("c", 2));

    @Test
    void tagStageOnlyRunsWhenTheRequestHasTags() {
        var stage = CandidatePipeline.tags((p, t) -> p.stream().filter(e -> e.deployment().id().equals("a")).toList());
        assertThat(ids(stage.apply(req(Set.of(), k -> false), pool))).containsExactly("a", "b", "c");
        assertThat(ids(stage.apply(req(null, k -> false), pool))).containsExactly("a", "b", "c");
        assertThat(ids(stage.apply(req(Set.of("x"), k -> false), pool))).containsExactly("a");
    }

    @Test
    void healthyStageDropsCoolingDeploymentsButNeverEmptiesThePool() {
        var stage = CandidatePipeline.healthy();
        assertThat(ids(stage.apply(req(Set.of(), k -> k.startsWith("a")), pool))).containsExactly("b", "c");
        assertThat(ids(stage.apply(req(Set.of(), k -> true), pool))).containsExactly("a", "b", "c");
    }

    @Test
    void saturationStageDropsSaturatedDeploymentsButNeverEmptiesThePool() {
        var some = CandidatePipeline.notSaturated(e -> e.deployment().id().equals("b"));
        assertThat(ids(some.apply(req(Set.of(), k -> false), pool))).containsExactly("a", "c");
        var all = CandidatePipeline.notSaturated(e -> true);
        assertThat(ids(all.apply(req(Set.of(), k -> false), pool))).containsExactly("a", "b", "c");
    }

    @Test
    void tierStageKeepsTheLowestOrder() {
        var stage = CandidatePipeline.lowestTier(e -> e.deployment().order());
        assertThat(ids(stage.apply(req(Set.of(), k -> false), pool))).containsExactly("a", "b");
        assertThat(ids(stage.apply(req(Set.of(), k -> false), List.of(entry("c", 2))))).containsExactly("c");
    }

    @Test
    void strategyStageNarrowsWithTheRequestsStrategy() {
        var stage = CandidatePipeline.strategy((s, p) -> s == SelectionStrategy.SIMPLE_SHUFFLE ? p.subList(0, 1) : p);
        assertThat(ids(stage.apply(req(Set.of(), k -> false), pool))).containsExactly("a");
    }

    @Test
    void hardStagesPassTheGroupAndFailTheirOwnWay() {
        var batch = CandidatePipeline.batch((g, p) -> {
            throw new LlmNoProviderFoundException(null, g);
        });
        assertThatThrownBy(() -> batch.apply(req(Set.of(), k -> false), pool)).isInstanceOf(LlmNoProviderFoundException.class);
        var region = CandidatePipeline.region((g, p) -> g.equals("g") ? p.subList(1, 3) : p);
        assertThat(ids(region.apply(req(Set.of(), k -> false), pool))).containsExactly("b", "c");
    }

    @Test
    void stagesRunInTheListedOrder() {
        var first = CandidatePipeline.lowestTier(e -> e.deployment().order()); // a, b
        var second = CandidatePipeline.notSaturated(e -> e.deployment().id().equals("a")); // b
        var pipeline = new CandidatePipeline(List.of(first, second));
        assertThat(ids(pipeline.run(req(Set.of(), k -> false), pool))).containsExactly("b");
        var reversed = new CandidatePipeline(List.of(second, first));
        assertThat(ids(reversed.run(req(Set.of(), k -> false), pool))).containsExactly("b");
        assertThat(pipeline.stages()).hasSize(2);
    }
}
