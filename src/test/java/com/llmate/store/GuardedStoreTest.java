package com.llmate.store;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuardedStoreTest {

    /** Fails on demand and counts the calls that reach it. */
    static class Flaky extends InMemorySharedStore {
        final AtomicBoolean down = new AtomicBoolean();
        final AtomicInteger reached = new AtomicInteger();

        @Override
        public java.util.Optional<String> get(String key) {
            reached.incrementAndGet();
            if (down.get()) {
                throw new IllegalStateException("connection refused");
            }
            return super.get(key);
        }
    }

    /** Same contract with a namespace in front: keys of the guarded view are unchanged. */
    static class NamespacedContract extends SharedStoreContract {
        private final SharedStore store = new GuardedStore(new InMemorySharedStore(), "ns");

        @Override
        protected SharedStore store() {
            return store;
        }
    }

    @Test
    void theNamespaceIsAddedBelowAndInvisibleAbove() {
        InMemorySharedStore raw = new InMemorySharedStore();
        GuardedStore g = new GuardedStore(raw, "llmate");
        g.set("a", "1", null);
        g.increment("n", 1, null);
        assertThat(raw.get("llmate:a")).contains("1");
        assertThat(g.getMany(java.util.List.of("a", "zz"))).isEqualTo(java.util.Map.of("a", "1"));
        assertThat(g.scan("")).containsExactlyInAnyOrder("a", "n");
    }

    @Test
    void theBreakerOpensAfterTheThresholdAndRefusesWithoutReachingTheBackend() {
        Flaky f = new Flaky();
        AtomicLong now = new AtomicLong(1000);
        GuardedStore g = new GuardedStore(f, null, 3, Duration.ofSeconds(60), now::get);
        f.down.set(true);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        }
        assertThat(g.state()).isEqualTo("open");
        int before = f.reached.get();
        assertThatThrownBy(() -> g.get("k")).isInstanceOfSatisfying(SharedStoreException.class,
                e -> assertThat(e.breakerOpen()).isTrue());
        assertThat(f.reached.get()).isEqualTo(before);
        assertThat(g.ping()).isFalse();
    }

    @Test
    void afterTheRecoveryTimeOneTrialCallClosesTheBreakerWhenItSucceeds() {
        Flaky f = new Flaky();
        AtomicLong now = new AtomicLong(1000);
        GuardedStore g = new GuardedStore(f, null, 1, Duration.ofSeconds(60), now::get);
        f.down.set(true);
        assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        now.addAndGet(61_000);
        assertThat(g.state()).isEqualTo("half-open");
        f.down.set(false);
        assertThat(g.get("k")).isEmpty();
        assertThat(g.state()).isEqualTo("closed");
    }

    @Test
    void aFailedTrialReopensTheBreakerForAnotherPeriod() {
        Flaky f = new Flaky();
        AtomicLong now = new AtomicLong(1000);
        GuardedStore g = new GuardedStore(f, null, 1, Duration.ofSeconds(60), now::get);
        f.down.set(true);
        assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        now.addAndGet(61_000);
        assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        assertThat(g.state()).isEqualTo("open");
    }

    @Test
    void aSuccessBetweenFailuresResetsTheStreak() {
        Flaky f = new Flaky();
        GuardedStore g = new GuardedStore(f, null, 2, Duration.ofSeconds(60), System::currentTimeMillis);
        f.down.set(true);
        assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        f.down.set(false);
        g.get("k");
        f.down.set(true);
        assertThatThrownBy(() -> g.get("k")).isInstanceOf(SharedStoreException.class);
        assertThat(g.state()).isEqualTo("closed");
    }
}
