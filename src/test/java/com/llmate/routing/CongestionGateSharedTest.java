package com.llmate.routing;

import com.llmate.gateway.DynamicQueueAdmission;
import com.llmate.routing.CongestionGate.*;
import com.llmate.store.InMemorySharedStore;
import com.llmate.store.JedisSharedStore;
import com.llmate.store.SharedStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The queue of one deployment shared by two instances through the store; also on Redis when LLMATE_TEST_REDIS is set. */
class CongestionGateSharedTest {

    private final long[] now = {System.currentTimeMillis()};

    private CongestionGate gate(SharedStore store) {
        CongestionGate g = new CongestionGate(CongestionGate.Settings.defaults(5), () -> now[0]);
        g.useSharedStore(store);
        return g;
    }

    private void scenario(SharedStore store) {
        CongestionGate a = gate(store);
        CongestionGate b = gate(store);
        String cap = "dep-" + UUID.randomUUID();

        Reply pass = a.admit(cap, "a1", 0, 5_000);
        assertThat(pass).isInstanceOf(PassThrough.class);
        a.report(cap, "a1", pass, Outcome.matchingFailure(0));
        // instance B sees the congestion A reported and queues behind it
        assertThat(b.congested(cap)).isTrue();
        assertThat(b.admit(cap, "b1", 1, 60_000)).isInstanceOf(Waiting.class);
        assertThat(a.admit(cap, "a2", 0, 60_000)).isInstanceOf(Waiting.class);
        assertThat(a.waiting(cap)).isEqualTo(2);

        now[0] += 1_000;
        // priority 0 (a2) goes first, whichever instance polls; the other waiter still waits
        assertThat(b.poll(cap, "b1")).isInstanceOf(Waiting.class);
        Reply p1 = a.poll(cap, "a2");
        assertThat(p1).isInstanceOf(Probe.class);
        assertThat(b.renew(cap, "a2", ((Probe) p1).token())).isTrue();
        b.report(cap, "a2", p1, Outcome.success()); // reported by the other instance: the lease is the state's, not the process's
        Reply p2 = b.poll(cap, "b1");
        assertThat(p2).isInstanceOf(Probe.class);
        a.report(cap, "b1", p2, Outcome.success());
        assertThat(a.congested(cap)).isFalse();
        assertThat(b.waiting(cap)).isZero();
        // healthy again: no state left in the store
        assertThat(store.get("dynamic_queue:" + cap)).isEmpty();
    }

    @Test
    void twoInstancesShareOneQueueInMemory() {
        scenario(new InMemorySharedStore(() -> now[0]));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LLMATE_TEST_REDIS", matches = ".+")
    void twoInstancesShareOneQueueOnRedis() {
        try (JedisSharedStore redis = JedisSharedStore.fromUrl(System.getenv("LLMATE_TEST_REDIS"))) {
            scenario(redis);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LLMATE_TEST_REDIS", matches = ".+")
    void compareAndSetOnRedisIsAtomic() {
        try (JedisSharedStore redis = JedisSharedStore.fromUrl(System.getenv("LLMATE_TEST_REDIS"))) {
            String k = "cas:" + UUID.randomUUID();
            assertThat(redis.compareAndSet(k, null, "1", Duration.ofSeconds(30))).isTrue();
            assertThat(redis.compareAndSet(k, null, "x", Duration.ofSeconds(30))).isFalse();
            assertThat(redis.compareAndSet(k, "0", "x", null)).isFalse();
            assertThat(redis.compareAndSet(k, "1", "2", null)).isTrue();
            assertThat(redis.get(k)).contains("2");
            redis.delete(k);
        }
    }

    @Test
    void aStoreThatFailsMeansTheRequestGoesOnWithoutTheQueue() {
        SharedStore dead = (SharedStore) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{SharedStore.class}, (p, m, args) -> {
                    throw new IllegalStateException("redis down");
                });
        CongestionGate g = gate(dead);
        assertThatThrownBy(() -> g.admit("c", "w", 0, 1000)).hasMessageContaining("redis down");
        var adm = new DynamicQueueAdmission(g, Duration.ofSeconds(1), () -> now[0], ms -> { });
        var ticket = adm.admit(new DynamicQueueAdmission.Budget(), "c", 0);
        ticket.overloaded(null); // does not throw either
        ticket.close();
    }
}
