package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Load tests of the least-busy, latency-buffer and usage-based strategies through {@link DeploymentRegistry#pick}, with
 * the registry's stats on a fake clock (round 261). Each test drives many picks and checks the distribution, not one
 * choice. The random source is seeded, so the counts are reproducible.
 */
class StrategyLoadTest {

    private static final String GROUP = "g";
    private static final String A = "g-a";
    private static final String B = "g-b";
    private static final String C = "g-c";

    private long[] now;
    private DeploymentRegistry registry;

    private DeploymentRegistry registry(String strategy, Map<String, Object> args) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getGroupStrategy().put(GROUP, strategy);
        args.forEach((k, v) -> props.getRouting().getStrategyArgs().put(k, (Double) v));
        List<LlmateProperties.ModelEntry> list = new ArrayList<>();
        for (String id : List.of(A, B, C)) {
            LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
            e.setId(id);
            e.setName(GROUP);
            e.setModel("m-" + id.substring(id.length() - 1));
            e.setBaseUrl("http://x");
            e.setWeight(1.0);
            list.add(e);
        }
        props.setModelList(list);
        Random seeded = new Random(42);
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), seeded::nextDouble);
        now = new long[] { 0 };
        dr.clock = () -> now[0];
        return dr;
    }

    /** The stats key of a deployment: the describe() of its resolution. */
    private static String key(DeploymentRegistry dr, String id) {
        return dr.byId(id).orElseThrow().describe();
    }

    private static String pickId(DeploymentRegistry dr) {
        return dr.pick(GROUP, k -> false).orElseThrow().describe();
    }

    @Test
    void leastBusyBalancesInFlightRequestsExactly() {
        registry = registry("least-busy", Map.of());
        Map<String, Integer> picks = new java.util.HashMap<>();
        // closed load: every pick stays in flight, so the least-busy rule must spread them evenly
        for (int i = 0; i < 99; i++) {
            String k = pickId(registry);
            registry.stats().begin(k);
            picks.merge(k, 1, Integer::sum);
        }
        assertThat(picks).hasSize(3);
        assertThat(picks.values()).containsOnly(33);
    }

    @Test
    void leastBusyAvoidsTheBusyDeploymentWhileOthersAreIdle() {
        registry = registry("least-busy", Map.of());
        for (int i = 0; i < 2; i++) {
            registry.stats().begin(key(registry, A));
        }
        int b = 0;
        int c = 0;
        for (int i = 0; i < 600; i++) {
            String k = pickId(registry);
            assertThat(k).isNotEqualTo(key(registry, A));
            if (k.equals(key(registry, B))) {
                b++;
            } else {
                c++;
            }
        }
        // idle deployments share the load evenly (weights are equal)
        assertThat(b).isBetween(240, 360);
        assertThat(c).isBetween(240, 360);
    }

    @Test
    void latencyBufferKeepsOnlyDeploymentsWithinTheBufferOfTheBest() {
        registry = registry("lowest-latency", Map.of("latency-buffer", 0.5));
        registry.stats().end(key(registry, A), 100);
        registry.stats().end(key(registry, B), 140); // within 1.5 x 100
        registry.stats().end(key(registry, C), 300); // outside
        int a = 0;
        int b = 0;
        for (int i = 0; i < 600; i++) {
            String k = pickId(registry);
            if (k.equals(key(registry, A))) {
                a++;
            } else if (k.equals(key(registry, B))) {
                b++;
            } else {
                throw new AssertionError("slow deployment picked: " + k);
            }
        }
        assertThat(a).isBetween(240, 360);
        assertThat(b).isBetween(240, 360);
    }

    @Test
    void usageBasedPicksTheLowestTokensThenFewestRequestsUntilTheWindowResets() {
        registry = registry("lowest-usage", Map.of());
        registry.stats().addTokens(key(registry, A), 1000);
        registry.stats().addTokens(key(registry, B), 10);
        registry.stats().addTokens(key(registry, C), 10);
        for (int i = 0; i < 3; i++) {
            registry.stats().begin(key(registry, B));
        }
        for (int i = 0; i < 2; i++) {
            registry.stats().begin(key(registry, C));
        }
        // tokens tie between B and C: the one with fewer requests wins every time
        for (int i = 0; i < 50; i++) {
            assertThat(pickId(registry)).isEqualTo(key(registry, C));
        }
        // one minute later the windows are empty: all three are candidates again
        now[0] += 61_000;
        Map<String, Integer> picks = new java.util.HashMap<>();
        for (int i = 0; i < 600; i++) {
            picks.merge(pickId(registry), 1, Integer::sum);
        }
        assertThat(picks).hasSize(3);
        for (int n : picks.values()) {
            assertThat(n).isBetween(140, 260);
        }
    }
}
