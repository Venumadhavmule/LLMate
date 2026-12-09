package com.llmate.routing;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The built-in {@link RoutingStrategy} classes, one per {@link SelectionStrategy} name. {@code CUSTOM} is not here:
 * its {@code DeploymentSelector} bean picks in {@code DeploymentRegistry.pick}, so it keeps the whole pool.
 */
final class RoutingStrategies {

    private static final RoutingStrategy KEEP_ALL = (probes, pool) -> pool;

    private static final Map<SelectionStrategy, RoutingStrategy> BUILT_IN = new EnumMap<>(SelectionStrategy.class);

    static {
        BUILT_IN.put(SelectionStrategy.SIMPLE_SHUFFLE, KEEP_ALL);
        BUILT_IN.put(SelectionStrategy.CUSTOM, KEEP_ALL);
        BUILT_IN.put(SelectionStrategy.LEAST_BUSY, new LeastBusy());
        BUILT_IN.put(SelectionStrategy.LOWEST_LATENCY, new LowestLatency());
        BUILT_IN.put(SelectionStrategy.LOWEST_COST, new LowestCost());
        BUILT_IN.put(SelectionStrategy.LOWEST_USAGE, new LowestUsage());
    }

    private RoutingStrategies() {
    }

    static RoutingStrategy of(SelectionStrategy strategy) {
        return BUILT_IN.get(strategy);
    }

    /** Fewest in-flight requests (LiteLLM {@code least-busy}). */
    static final class LeastBusy implements RoutingStrategy {
        @Override
        public List<DeploymentRegistry.Entry> narrow(Probes p, List<DeploymentRegistry.Entry> pool) {
            int min = pool.stream().mapToInt(p::inFlight).min().orElse(0);
            return pool.stream().filter(e -> p.inFlight(e) == min).toList();
        }
    }

    /** Lowest latency; no sample (-1) sorts first so every deployment gets measured (LiteLLM {@code latency-based-routing}). */
    static final class LowestLatency implements RoutingStrategy {
        @Override
        public List<DeploymentRegistry.Entry> narrow(Probes p, List<DeploymentRegistry.Entry> pool) {
            double min = pool.stream().mapToDouble(p::latency).min().orElse(-1);
            // every deployment within (1 + buffer) x the best measured latency stays eligible
            double limit = min <= 0 ? min : min * (1 + p.latencyBuffer());
            return pool.stream().filter(e -> p.latency(e) <= limit).toList();
        }
    }

    /** Cheapest configured price (LiteLLM {@code cost-based-routing}). */
    static final class LowestCost implements RoutingStrategy {
        @Override
        public List<DeploymentRegistry.Entry> narrow(Probes p, List<DeploymentRegistry.Entry> pool) {
            double min = pool.stream().mapToDouble(p::cost).min().orElse(Double.MAX_VALUE);
            return pool.stream().filter(e -> p.cost(e) == min).toList();
        }
    }

    /** Fewest tokens in the last minute, then fewest requests (LiteLLM {@code usage-based-routing}). */
    static final class LowestUsage implements RoutingStrategy {
        @Override
        public List<DeploymentRegistry.Entry> narrow(Probes p, List<DeploymentRegistry.Entry> pool) {
            long minTok = pool.stream().mapToLong(p::tokensLastMinute).min().orElse(0);
            List<DeploymentRegistry.Entry> byTok = pool.stream().filter(e -> p.tokensLastMinute(e) == minTok).toList();
            int minReq = byTok.stream().mapToInt(p::requestsLastMinute).min().orElse(0);
            return byTok.stream().filter(e -> p.requestsLastMinute(e) == minReq).toList();
        }
    }
}
