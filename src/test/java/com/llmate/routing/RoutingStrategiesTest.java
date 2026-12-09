package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Table tests of each built-in {@link RoutingStrategy} with fake numbers per deployment (no stats, no clock). */
class RoutingStrategiesTest {

    /** Numbers per deployment id; missing ids read as zero / no sample. */
    static final class FakeProbes implements RoutingStrategy.Probes {
        final Map<String, Integer> inFlight = new HashMap<>();
        final Map<String, Double> latency = new HashMap<>();
        final Map<String, Double> cost = new HashMap<>();
        final Map<String, Long> tokens = new HashMap<>();
        final Map<String, Integer> requests = new HashMap<>();
        double buffer;

        @Override
        public int inFlight(DeploymentRegistry.Entry e) {
            return inFlight.getOrDefault(id(e), 0);
        }

        @Override
        public double latency(DeploymentRegistry.Entry e) {
            return latency.getOrDefault(id(e), -1.0);
        }

        @Override
        public double cost(DeploymentRegistry.Entry e) {
            return cost.getOrDefault(id(e), Double.MAX_VALUE);
        }

        @Override
        public long tokensLastMinute(DeploymentRegistry.Entry e) {
            return tokens.getOrDefault(id(e), 0L);
        }

        @Override
        public int requestsLastMinute(DeploymentRegistry.Entry e) {
            return requests.getOrDefault(id(e), 0);
        }

        @Override
        public double latencyBuffer() {
            return buffer;
        }

        private static String id(DeploymentRegistry.Entry e) {
            return e.deployment().id();
        }
    }

    static DeploymentRegistry.Entry entry(String id) {
        return new DeploymentRegistry.Entry(new Deployment(id, "g", "openai", "m", null, null, 1), null);
    }

    static List<String> ids(List<DeploymentRegistry.Entry> es) {
        return es.stream().map(e -> e.deployment().id()).toList();
    }

    @Test
    void simpleShuffleAndCustomKeepTheWholePool() {
        List<DeploymentRegistry.Entry> pool = List.of(entry("a"), entry("b"));
        FakeProbes p = new FakeProbes();
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.SIMPLE_SHUFFLE).narrow(p, pool))).containsExactly("a", "b");
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.CUSTOM).narrow(p, pool))).containsExactly("a", "b");
    }

    @Test
    void leastBusyKeepsTheFewestInFlight() {
        FakeProbes p = new FakeProbes();
        p.inFlight.put("a", 3);
        p.inFlight.put("b", 1);
        p.inFlight.put("c", 1);
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.LEAST_BUSY)
                .narrow(p, List.of(entry("a"), entry("b"), entry("c"))))).containsExactly("b", "c");
    }

    @Test
    void lowestLatencyKeepsDeploymentsWithinTheBufferOfTheBest() {
        FakeProbes p = new FakeProbes();
        p.buffer = 0.5;
        p.latency.put("a", 100.0);
        p.latency.put("b", 140.0); // within 1.5 x 100
        p.latency.put("c", 200.0);
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.LOWEST_LATENCY)
                .narrow(p, List.of(entry("a"), entry("b"), entry("c"))))).containsExactly("a", "b");
    }

    @Test
    void lowestLatencyPutsUnmeasuredDeploymentsFirst() {
        FakeProbes p = new FakeProbes();
        p.latency.put("a", 50.0);
        // "b" has no sample (-1): it is the minimum, so it is measured first and alone
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.LOWEST_LATENCY)
                .narrow(p, List.of(entry("a"), entry("b"))))).containsExactly("b");
    }

    @Test
    void lowestCostKeepsTheCheapest() {
        FakeProbes p = new FakeProbes();
        p.cost.put("a", 2.0);
        p.cost.put("b", 1.0);
        p.cost.put("c", 1.0);
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.LOWEST_COST)
                .narrow(p, List.of(entry("a"), entry("b"), entry("c"))))).containsExactly("b", "c");
    }

    @Test
    void lowestUsageKeepsFewestTokensThenFewestRequests() {
        FakeProbes p = new FakeProbes();
        p.tokens.put("a", 10L);
        p.tokens.put("b", 5L);
        p.tokens.put("c", 5L);
        p.requests.put("b", 4);
        p.requests.put("c", 2);
        assertThat(ids(RoutingStrategies.of(SelectionStrategy.LOWEST_USAGE)
                .narrow(p, List.of(entry("a"), entry("b"), entry("c"))))).containsExactly("c");
    }
}
