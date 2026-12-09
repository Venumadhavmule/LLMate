package com.llmate.store;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** What every {@link SharedStore} must do; a Jedis or JDBC store extends this class. Uses real time with short ttls. */
public abstract class SharedStoreContract {

    protected abstract SharedStore store();

    private static final Duration SHORT = Duration.ofMillis(300);
    private static final Duration LONG = Duration.ofSeconds(60);

    private String key(String name) {
        return "contract:" + java.util.UUID.randomUUID() + ":" + name;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void setGetDeleteAndExpiry() {
        String k = key("a");
        assertThat(store().get(k)).isEmpty();
        store().set(k, "v", SHORT);
        assertThat(store().get(k)).contains("v");
        pause(450);
        assertThat(store().get(k)).isEmpty();
        store().set(k, "w", null);
        assertThat(store().ttl(k)).isEmpty();
        assertThat(store().delete(k)).isTrue();
        assertThat(store().delete(k)).isFalse();
    }

    @Test
    void getManyOmitsAbsentKeys() {
        String a = key("a");
        String b = key("b");
        store().set(a, "1", LONG);
        assertThat(store().getMany(List.of(a, b))).isEqualTo(Map.of(a, "1"));
    }

    @Test
    void setIfAbsentIsALock() {
        String k = key("lock");
        assertThat(store().setIfAbsent(k, "me", SHORT)).isTrue();
        assertThat(store().setIfAbsent(k, "you", SHORT)).isFalse();
        assertThat(store().get(k)).contains("me");
        pause(450);
        assertThat(store().setIfAbsent(k, "you", LONG)).isTrue();
    }

    @Test
    void incrementStartsAFixedWindowAndDoesNotRefreshIt() {
        String k = key("n");
        assertThat(store().increment(k, 1, Duration.ofSeconds(30))).isEqualTo(1);
        assertThat(store().increment(k, 2.5, Duration.ofHours(5))).isEqualTo(3.5);
        assertThat(store().ttl(k).orElseThrow()).isLessThanOrEqualTo(Duration.ofSeconds(30));
        store().set(key("whole"), "x", LONG);
        String w = key("w");
        store().increment(w, 2, LONG);
        assertThat(store().get(w)).contains("2");
    }

    @Test
    void incrementWindowEndsWithTheTtl() {
        String k = key("n");
        store().increment(k, 5, SHORT);
        pause(450);
        assertThat(store().increment(k, 1, LONG)).isEqualTo(1);
    }

    @Test
    void floorClampsAtZero() {
        String k = key("f");
        assertThat(store().incrementWithFloor(k, -1, LONG)).isEqualTo(0);
        assertThat(store().incrementWithFloor(k, 3, LONG)).isEqualTo(3);
        assertThat(store().incrementWithFloor(k, -5, LONG)).isEqualTo(0);
    }

    @Test
    void incrementIfBelowRejectsWithoutChangingAnything() {
        String k = key("lim");
        assertThat(store().incrementIfBelow(k, 3, 5, LONG)).isEqualTo(new SharedStore.Increment(true, 3));
        assertThat(store().incrementIfBelow(k, 3, 5, LONG)).isEqualTo(new SharedStore.Increment(false, 3));
        assertThat(store().incrementIfBelow(k, 2, 5, LONG)).isEqualTo(new SharedStore.Increment(true, 5));
    }

    @Test
    void incrementIfBelowIsAtomicUnderContention() throws Exception {
        String k = key("race");
        AtomicInteger accepted = new AtomicInteger();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var futures = IntStream.range(0, 100).mapToObj(i -> pool.submit(() -> {
                if (store().incrementIfBelow(k, 1, 10, LONG).accepted()) {
                    accepted.incrementAndGet();
                }
            })).toList();
            for (var f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(accepted.get()).isEqualTo(10);
        assertThat(store().get(k)).contains("10");
    }

    @Test
    void claimKeepsAnEligiblePinAndReplacesAnIneligibleOne() {
        String k = key("pin");
        assertThat(store().claim(k, "dep-a", LONG, v -> true)).isEqualTo("dep-a");
        assertThat(store().claim(k, "dep-b", LONG, v -> true)).isEqualTo("dep-a");
        assertThat(store().claim(k, "dep-b", LONG, v -> false)).isEqualTo("dep-b");
        assertThat(store().get(k)).contains("dep-b");
    }

    @Test
    void claimExtendsTheTtlOfAKeptPin() {
        String k = key("pin");
        store().claim(k, "dep-a", Duration.ofSeconds(5), v -> true);
        store().claim(k, "dep-b", LONG, v -> true);
        assertThat(store().ttl(k).orElseThrow()).isGreaterThan(Duration.ofSeconds(30));
    }

    @Test
    void compareAndDeleteReleasesOnlyTheOwnersLock() {
        String k = key("lock");
        store().setIfAbsent(k, "owner-1", LONG);
        assertThat(store().compareAndDelete(k, "owner-2")).isFalse();
        assertThat(store().get(k)).contains("owner-1");
        assertThat(store().compareAndDelete(k, "owner-1")).isTrue();
        assertThat(store().get(k)).isEmpty();
    }

    @Test
    void expireOnlyTouchesExistingKeys() {
        String k = key("e");
        assertThat(store().expire(k, SHORT)).isFalse();
        store().set(k, "v", null);
        assertThat(store().expire(k, SHORT)).isTrue();
        assertThat(store().ttl(k)).isPresent();
        pause(450);
        assertThat(store().get(k)).isEmpty();
    }

    @Test
    void pubSubAndScanWhenTheBackendHasThem() {
        if (store().capabilities().contains(SharedStore.Capability.PUB_SUB)) {
            String ch = key("ch");
            var got = new java.util.concurrent.CopyOnWriteArrayList<String>();
            try (var sub = store().subscribe(ch, got::add)) {
                pause(200);
                store().publish(ch, "hello");
                for (int i = 0; i < 20 && got.isEmpty(); i++) {
                    pause(50);
                }
            }
            assertThat(got).containsExactly("hello");
        }
        if (store().capabilities().contains(SharedStore.Capability.SCAN)) {
            String p = key("scan");
            store().set(p + ":1", "a", LONG);
            store().set(p + ":2", "b", LONG);
            assertThat(Set.copyOf(store().scan(p))).isEqualTo(Set.of(p + ":1", p + ":2"));
        }
    }

    @Test
    void pingAnswers() {
        assertThat(store().ping()).isTrue();
    }
}
