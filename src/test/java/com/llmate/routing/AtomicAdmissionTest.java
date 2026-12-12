package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** {@link DeploymentStats#tryBegin}: the rpm / tpm check and the reservation are one step. */
class AtomicAdmissionTest {

    @Test
    void sequentialCallsStopAtTheRequestLimit() {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isTrue();
        assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isTrue();
        assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isFalse();
        assertThat(s.requestsLastMinute("d/m")).isEqualTo(2); // the refused one is not recorded
    }

    @Test
    void tokenClaimCountsAgainstTheTokenLimitAndIsRefundedOnFailure() {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        var first = s.tryBegin("d/m", 600, 0, 1_000);
        assertThat(first.accepted()).isTrue();
        assertThat(s.tryBegin("d/m", 500, 0, 1_000).accepted()).isFalse(); // 600 + 500 > 1000
        assertThat(s.requestsLastMinute("d/m")).isEqualTo(1);
        first.reservation().settle(0); // the call failed: refund
        assertThat(s.tryBegin("d/m", 500, 0, 1_000).accepted()).isTrue();
    }

    @Test
    void noLimitMeansNoCheckAndNoClaim() {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        var a = s.tryBegin("d/m", 10, 0, 0);
        assertThat(a.accepted()).isTrue();
        assertThat(a.reservation()).isNull();
        assertThat(s.inFlight("d/m")).isEqualTo(1);
    }

    @Test
    void concurrentCallersGetExactlyTheLimit() throws Exception {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        int limit = 7;
        int callers = 64;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                Callable<Boolean> c = () -> s.tryBegin("d/m", 0, limit, 0).accepted();
                results.add(pool.submit(c));
            }
            long accepted = 0;
            for (Future<Boolean> f : results) {
                if (f.get()) {
                    accepted++;
                }
            }
            assertThat(accepted).isEqualTo(limit);
            assertThat(s.requestsLastMinute("d/m")).isEqualTo(limit);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theRequestWindowIsSharedAcrossInstancesThroughTheStore() {
        var store = new com.llmate.store.InMemorySharedStore(() -> 1_000L);
        DeploymentStats a = new DeploymentStats(() -> 1_000L);
        DeploymentStats b = new DeploymentStats(() -> 1_000L);
        a.useSharedStore(store, java.time.Duration.ofMinutes(10), java.time.Duration.ZERO);
        b.useSharedStore(store, java.time.Duration.ofMinutes(10), java.time.Duration.ZERO);
        try {
            int accepted = 0;
            for (int i = 0; i < 3; i++) {
                accepted += a.tryBegin("d/m", 0, 3, 0).accepted() ? 1 : 0;
                accepted += b.tryBegin("d/m", 0, 3, 0).accepted() ? 1 : 0;
            }
            assertThat(accepted).isEqualTo(3); // one fleet-wide limit, not one per instance
            assertThat(b.tryBegin("d/m", 0, 3, 0).accepted()).isFalse();
        } finally {
            a.useSharedStore(null, null, null);
            b.useSharedStore(null, null, null);
        }
    }

    @Test
    void aBrokenStoreFallsBackToTheLocalDecision() {
        var inner = new com.llmate.store.InMemorySharedStore(() -> 1_000L);
        com.llmate.store.SharedStore broken = (com.llmate.store.SharedStore) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] { com.llmate.store.SharedStore.class }, (proxy, m, args) -> {
                if (m.getName().equals("incrementIfBelow")) {
                    throw new com.llmate.store.SharedStoreException("down", null);
                }
                try {
                    return m.invoke(inner, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        s.useSharedStore(broken, java.time.Duration.ofMinutes(10), java.time.Duration.ZERO);
        try {
            assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isTrue();
            assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isTrue();
            assertThat(s.tryBegin("d/m", 0, 2, 0).accepted()).isFalse(); // the local window still limits
        } finally {
            s.useSharedStore(null, null, null);
        }
    }

    @Test
    void inputClaimIsTakenAndSettledWithTheRealUsage() {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        var caps = new DeploymentStats.Caps(0, 0, 100, 0);
        var first = s.tryBegin("d/m", caps, 60, 60, 0);
        assertThat(first.accepted()).isTrue();
        assertThat(s.tryBegin("d/m", caps, 60, 60, 0).accepted()).isFalse(); // 60 + 60 > 100
        first.claim().settle(com.llmate.model.LlmUsage.of(10, 0)); // the call used 10 input tokens
        assertThat(s.inputTokensLastMinute("d/m")).isEqualTo(10);
        assertThat(s.tryBegin("d/m", caps, 60, 60, 0).accepted()).isTrue(); // 10 + 60 <= 100
    }

    @Test
    void outputClaimIsRefundedWhenTheCallFails() {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        var caps = new DeploymentStats.Caps(0, 0, 0, 50);
        var first = s.tryBegin("d/m", caps, 40, 0, 40);
        assertThat(first.accepted()).isTrue();
        assertThat(s.tryBegin("d/m", caps, 40, 0, 40).accepted()).isFalse(); // 40 + 40 > 50
        first.claim().refund();
        assertThat(s.outputTokensLastMinute("d/m")).isZero();
        assertThat(s.tryBegin("d/m", caps, 40, 0, 40).accepted()).isTrue();
    }
}
