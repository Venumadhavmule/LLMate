package com.llmate.routing;

import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * The candidate narrowing of a pick, as an ordered list of stages (round 266, part of 18.2 e). Each stage takes the
 * pool the previous one left and returns the narrowed pool; the last step of a pick (the weighted random choice, or a
 * custom selector) is not a stage. The stages are built by {@link DeploymentRegistry}; a new candidate rule is one new
 * stage in the list.
 *
 * <p>Two rules recur: a soft rule (cooldown, saturation) never empties the pool, so it keeps the whole pool when no
 * candidate passes; a hard rule (region, batch, custom filters) fails the pick when nothing passes.
 */
final class CandidatePipeline {

    /** What a pick asks for: the group, the request tags, the cooldown test and the strategy it resolved to. */
    record PickRequest(String group, Set<String> tags, Predicate<String> coolingDown,
                       SelectionStrategy strategy) {
    }

    /** One narrowing step of the candidate list. */
    @FunctionalInterface
    interface Stage {
        List<DeploymentRegistry.Entry> apply(PickRequest request, List<DeploymentRegistry.Entry> pool);
    }

    private final List<Stage> stages;

    CandidatePipeline(List<Stage> stages) {
        this.stages = List.copyOf(stages);
    }

    List<Stage> stages() {
        return stages;
    }

    List<DeploymentRegistry.Entry> run(PickRequest request, List<DeploymentRegistry.Entry> all) {
        List<DeploymentRegistry.Entry> pool = all;
        for (Stage s : stages) {
            pool = s.apply(request, pool);
        }
        return pool;
    }

    /** Request tags narrow the group to the deployments whose tag patterns match (only when the request has tags). */
    static Stage tags(BiFunction<List<DeploymentRegistry.Entry>, Set<String>, List<DeploymentRegistry.Entry>> filterByTags) {
        return (r, pool) -> r.tags() != null && !r.tags().isEmpty() ? filterByTags.apply(pool, r.tags()) : pool;
    }

    /** The request's region: the deployments of that region, or a hard failure (see the registry's region check). */
    static Stage region(BiFunction<String, List<DeploymentRegistry.Entry>, List<DeploymentRegistry.Entry>> fitRegion) {
        return (r, pool) -> fitRegion.apply(r.group(), pool);
    }

    /** Soft: the deployments not cooling down; when all cool, the whole pool stays (never an empty pool). */
    static Stage healthy() {
        return (r, pool) -> {
            List<DeploymentRegistry.Entry> ok = pool.stream()
                    .filter(e -> !r.coolingDown().test(e.resolution().describe())).toList();
            return ok.isEmpty() ? pool : ok;
        };
    }

    /** Soft: the deployments below their soft caps; when all are saturated, the whole pool stays. */
    static Stage notSaturated(Predicate<DeploymentRegistry.Entry> saturated) {
        return (r, pool) -> {
            List<DeploymentRegistry.Entry> free = pool.stream().filter(e -> !saturated.test(e)).toList();
            return free.isEmpty() ? pool : free;
        };
    }

    /** Hard: the {@code CandidateFilter} beans in order (the registry's custom filters); an empty answer fails the pick. */
    static Stage customFilters(BiFunction<PickRequest, List<DeploymentRegistry.Entry>, List<DeploymentRegistry.Entry>> filters) {
        return (r, pool) -> filters.apply(r, pool);
    }

    /** Hard: the deployments whose {@code max-batch-size} fits the batch on the thread (none = no provider). */
    static Stage batch(BiFunction<String, List<DeploymentRegistry.Entry>, List<DeploymentRegistry.Entry>> fitBatch) {
        return (r, pool) -> fitBatch.apply(r.group(), pool);
    }

    /** The lowest {@code order} tier of the pool (LiteLLM priority). */
    static Stage lowestTier(java.util.function.ToIntFunction<DeploymentRegistry.Entry> orderOf) {
        return (r, pool) -> {
            int tier = pool.stream().mapToInt(orderOf).min().orElse(1);
            return pool.stream().filter(e -> orderOf.applyAsInt(e) == tier).toList();
        };
    }

    /** Strategy narrowing: the built-in strategy keeps the candidates it prefers. */
    static Stage strategy(BiFunction<SelectionStrategy, List<DeploymentRegistry.Entry>, List<DeploymentRegistry.Entry>> narrow) {
        return (r, pool) -> narrow.apply(r.strategy(), pool);
    }
}
