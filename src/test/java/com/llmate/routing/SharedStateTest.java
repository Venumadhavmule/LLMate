package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.store.InMemorySharedStore;
import com.llmate.store.SharedStore;
import com.llmate.store.SharedStoreException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Cooldowns (S4) and per-minute usage (S5) seen by two instances that share one store. */
class SharedStateTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private final AtomicBoolean down = new AtomicBoolean();
    private final SharedStore store = new InMemorySharedStore(now::get) {
        @Override public java.util.Optional<String> get(String k) { fail(); return super.get(k); }
        @Override public java.util.Map<String, String> getMany(java.util.Collection<String> k) { fail(); return super.getMany(k); }
        @Override public void set(String k, String v, Duration t) { fail(); super.set(k, v, t); }
        @Override public double increment(String k, double d, Duration t) { fail(); return super.increment(k, d, t); }
        @Override public boolean delete(String k) { fail(); return super.delete(k); }
        private void fail() { if (down.get()) { throw new SharedStoreException("down", false); } }
    };

    private static LlmException err(int status, LlmFailureKind k) {
        return new LlmProviderException("openai", "boom", status, k, null, null);
    }

    private Cooldowns cooldowns(int allowedFails) {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().getCooldown().setEnabled(true);
        p.getRouting().getCooldown().setAllowedFails(allowedFails);
        Cooldowns c = new Cooldowns(p);
        c.setClock(now::get);
        c.useSharedStore(store, Duration.ofSeconds(1));
        return c;
    }

    @Test
    void aCooldownSetByOneInstanceIsSeenByTheOtherAndEndsWithTheCooldown() {
        Cooldowns a = cooldowns(2);
        Cooldowns b = cooldowns(2);
        assertThat(b.isCoolingDown("dep/m")).isFalse();
        a.onFailure("dep/m", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(a.isCoolingDown("dep/m")).isTrue();
        now.addAndGet(1_100); // past b's read throttle
        assertThat(b.isCoolingDown("dep/m")).isTrue();
        assertThat(store.get("deployment:dep/m:cooldown")).isPresent();
        now.addAndGet(5_001);
        assertThat(b.isCoolingDown("dep/m")).isFalse();
    }

    @Test
    void failuresAreCountedAcrossInstances() {
        Cooldowns a = cooldowns(2);
        Cooldowns b = cooldowns(2);
        a.onFailure("dep/m", err(500, LlmFailureKind.INTERNAL_SERVER));
        b.onFailure("dep/m", err(500, LlmFailureKind.INTERNAL_SERVER));
        assertThat(a.isCoolingDown("dep/m")).isFalse();
        b.onFailure("dep/m", err(500, LlmFailureKind.INTERNAL_SERVER)); // 3rd failure fleet-wide > 2 allowed
        assertThat(b.isCoolingDown("dep/m")).isTrue();
    }

    @Test
    void aSuccessClearsTheSharedCooldownToo() {
        Cooldowns a = cooldowns(2);
        Cooldowns b = cooldowns(2);
        a.onFailure("dep/m", err(429, LlmFailureKind.RATE_LIMIT));
        now.addAndGet(1_100);
        assertThat(b.isCoolingDown("dep/m")).isTrue();
        a.onSuccess("dep/m");
        assertThat(store.get("deployment:dep/m:cooldown")).isEmpty();
    }

    @Test
    void aStoreOutageLeavesLocalCooldownsWorking() {
        Cooldowns a = cooldowns(2);
        down.set(true);
        a.onFailure("dep/m", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(a.isCoolingDown("dep/m")).isTrue();
        assertThat(a.isCoolingDown("other/m")).isFalse();
    }

    private DeploymentStats stats() {
        DeploymentStats s = new DeploymentStats(now::get);
        s.useSharedStore(store, Duration.ofHours(1), Duration.ofSeconds(1)); // flushed by hand below
        return s;
    }

    @Test
    void usageOfOneInstanceCountsAgainstTheOthersMinute() {
        DeploymentStats a = stats();
        DeploymentStats b = stats();
        a.begin("dep/m");
        a.begin("dep/m");
        a.addTokens("dep/m", 300);
        assertThat(b.requestsLastMinute("dep/m")).isZero(); // not pushed yet
        a.flushShared();
        now.addAndGet(1_100);
        assertThat(b.requestsLastMinute("dep/m")).isEqualTo(2);
        assertThat(b.tokensLastMinute("dep/m")).isEqualTo(300);
        assertThat(a.requestsLastMinute("dep/m")).isEqualTo(2);
    }

    @Test
    void theCounterKeyFollowsLitellmAndTheMinuteWindowExpires() {
        DeploymentStats a = stats();
        a.begin("dep-1/gpt-4o");
        a.flushShared();
        String key = a.usageKey("dep-1/gpt-4o", "rpm");
        assertThat(key).startsWith("global_router:dep-1:gpt-4o:rpm:").matches(".*:\\d\\d-\\d\\d$");
        assertThat(store.get(key)).contains("1");
        now.addAndGet(61_000);
        assertThat(store.get(key)).isEmpty();
    }

    @Test
    void aReservationIsSettledOnTheSharedCounterToo() {
        DeploymentStats a = stats();
        var r = a.reserveTokens("dep/m", 1000);
        r.settle(200);
        a.flushShared();
        assertThat(store.get(a.usageKey("dep/m", "tpm"))).contains("200");
    }

    @Test
    void aDownStoreFallsBackToTheLocalMinute() {
        DeploymentStats a = stats();
        down.set(true);
        a.begin("dep/m");
        assertThat(a.requestsLastMinute("dep/m")).isEqualTo(1);
        assertThat(a.tokensLastMinute("dep/m")).isZero();
    }

    @Test
    void theGatewayWiresBothFamiliesOnlyWhenTheStoreIsNotMemory() {
        for (String type : new String[] {"memory", "redis"}) {
            var r = new RouterTestSupport.Rig().configure(p -> {
                p.getRouting().getCooldown().setEnabled(true);
                p.getStore().setType(type);
            }).build(new RouterTestSupport.FakeAdapter("openai").thenOk("x"));
            InMemorySharedStore st = new InMemorySharedStore();
            r.gateway.useSharedStore(st);
            r.gateway.cooldowns().onFailure("openai/m", err(429, LlmFailureKind.RATE_LIMIT));
            r.gateway.router().deployments().stats().begin("openai/m");
            r.gateway.router().deployments().stats().flushShared();
            // redis: cooldown, allowed-fails, the rpm window and the in-flight counter (least-busy); memory: none
            assertThat(st.scan("")).as(type).hasSize("redis".equals(type) ? 4 : 0);
        }
    }
}
