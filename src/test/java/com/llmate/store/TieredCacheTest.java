package com.llmate.store;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class TieredCacheTest {

    static class Counting extends InMemorySharedStore {
        final AtomicBoolean down = new AtomicBoolean();
        final AtomicInteger manyCalls = new AtomicInteger();

        Counting(AtomicLong clock) {
            super(clock::get);
        }

        private void check() {
            if (down.get()) {
                throw new SharedStoreException("down", false);
            }
        }

        @Override public java.util.Optional<String> get(String k) { check(); return super.get(k); }
        @Override public Map<String, String> getMany(java.util.Collection<String> k) { manyCalls.incrementAndGet(); check(); return super.getMany(k); }
        @Override public void set(String k, String v, Duration t) { check(); super.set(k, v, t); }
        @Override public double increment(String k, double d, Duration t) { check(); return super.increment(k, d, t); }
    }

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Counting store = new Counting(now);

    private TieredCache cache() {
        return new TieredCache(store, Duration.ofSeconds(5), Duration.ofSeconds(1), now::get);
    }

    @Test
    void aValueWrittenByAnotherInstanceIsReadThroughAndBackfilled() {
        store.set("k", "v", Duration.ofMinutes(1));
        TieredCache c = cache();
        assertThat(c.getLocal("k")).isEmpty();
        assertThat(c.get("k")).contains("v");
        assertThat(c.getLocal("k")).contains("v");
    }

    @Test
    void memoryHoldsAValueNoLongerThanItsTtlAndTheMemoryCap() {
        TieredCache c = cache();
        c.set("k", "v", Duration.ofMinutes(1));
        assertThat(store.get("k")).contains("v");
        now.addAndGet(6_000);
        assertThat(c.getLocal("k")).isEmpty();
        assertThat(c.get("k")).contains("v");
    }

    @Test
    void getManyAsksTheStoreOncePerThrottleWindowForMissingKeys() {
        TieredCache c = cache();
        assertThat(c.getMany(List.of("a", "b"))).isEmpty();
        assertThat(store.manyCalls.get()).isEqualTo(1);
        store.set("a", "1", null);
        assertThat(c.getMany(List.of("a", "b"))).isEmpty(); // throttled: still within 1 s
        assertThat(store.manyCalls.get()).isEqualTo(1);
        now.addAndGet(1_100);
        assertThat(c.getMany(List.of("a", "b"))).isEqualTo(Map.of("a", "1"));
    }

    @Test
    void aFailedStoreReadIsNotThrottledAndNotCachedAsEmpty() {
        TieredCache c = cache();
        store.set("a", "1", null);
        store.down.set(true);
        assertThat(c.getMany(List.of("a"))).isEmpty();
        store.down.set(false);
        assertThat(c.getMany(List.of("a"))).isEqualTo(Map.of("a", "1"));
        store.down.set(true);
        assertThat(c.get("zz")).isEmpty();
    }

    @Test
    void incrementTakesTheStoreTotalAndFallsBackToTheLocalOne() {
        TieredCache a = cache();
        TieredCache b = cache();
        assertThat(a.increment("n", 1, Duration.ofMinutes(1))).isEqualTo(1);
        assertThat(b.increment("n", 1, Duration.ofMinutes(1))).isEqualTo(2);
        store.down.set(true);
        assertThat(a.increment("n", 1, Duration.ofMinutes(1))).isEqualTo(2); // a never saw b's increment: its own 1 + 1
    }

    @Test
    void queuedIncrementsAreLocalAtOnceAndReachTheStoreOnFlush() {
        TieredCache a = cache();
        a.queueIncrement("n", 2, Duration.ofMinutes(1));
        a.queueIncrement("n", 3, Duration.ofMinutes(1));
        assertThat(a.localNumberOf("n")).isEqualTo(5);
        assertThat(store.get("n")).isEmpty();
        assertThat(a.flush()).isTrue();
        assertThat(store.get("n")).contains("5");
    }

    @Test
    void flushMergesWhatOtherInstancesAddedWithTheLitellmRule() {
        TieredCache a = cache();
        TieredCache b = cache();
        a.queueIncrement("n", 2, Duration.ofMinutes(1));
        b.queueIncrement("n", 3, Duration.ofMinutes(1));
        a.flush();
        b.flush();      // store total is 5
        a.flush();      // nothing queued
        a.queueIncrement("n", 1, Duration.ofMinutes(1));
        a.flush();      // store 6, local was 2 -> 3 <= 6 -> store total + delta since snapshot (0)
        assertThat(a.localNumberOf("n")).isEqualTo(6);
        assertThat(b.localNumberOf("n")).isEqualTo(5); // adopted the store total at its own flush
    }

    @Test
    void aFailedFlushKeepsTheDeltasForTheNextOne() {
        TieredCache a = cache();
        a.queueIncrement("n", 4, Duration.ofMinutes(1));
        store.down.set(true);
        assertThat(a.flush()).isFalse();
        store.down.set(false);
        assertThat(a.flush()).isTrue();
        assertThat(store.get("n")).contains("4");
    }

    @Test
    void withoutAStoreItIsAPlainLocalCache() {
        TieredCache c = new TieredCache(null);
        c.set("k", "v", null);
        c.queueIncrement("n", 2, null);
        assertThat(c.get("k")).contains("v");
        assertThat(c.flush()).isTrue();
        assertThat(c.hasStore()).isFalse();
        assertThat(c.increment("n", 1, null)).isEqualTo(3);
    }
}
