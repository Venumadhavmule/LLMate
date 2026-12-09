package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmUsage;
import com.llmate.store.InMemorySharedStore;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** itpm / otpm (minute) and rpd / tpd (day) counters are shared across instances like rpm / tpm. */
class StoredWindowsTest {

    private static DeploymentStats instance(InMemorySharedStore store) {
        DeploymentStats s = new DeploymentStats(() -> 1_000L);
        s.useSharedStore(store, Duration.ofMinutes(10), Duration.ZERO);
        return s;
    }

    @Test
    void minuteTokenWindowsAreSeenByTheOtherInstance() {
        var store = new InMemorySharedStore(() -> 1_000L);
        DeploymentStats a = instance(store);
        DeploymentStats b = instance(store);
        try {
            a.addUsage("d/m", LlmUsage.of(100, 20));
            assertThat(a.flushShared()).isTrue();
            assertThat(b.inputTokensLastMinute("d/m")).isEqualTo(100);
            assertThat(b.outputTokensLastMinute("d/m")).isEqualTo(20);
            assertThat(store.get("global_router:d:m:itpm:00-00")).isPresent();
        } finally {
            a.useSharedStore(null, null, null);
            b.useSharedStore(null, null, null);
        }
    }

    @Test
    void dayWindowsUseTheUtcDateAndAreSeenByTheOtherInstance() {
        var store = new InMemorySharedStore(() -> 1_000L);
        DeploymentStats a = instance(store);
        DeploymentStats b = instance(store);
        try {
            a.trackDaily("d/m"); // day counters are shared only for deployments with an rpd / tpd cap
            b.trackDaily("d/m");
            a.begin("d/m");
            a.addUsage("d/m", LlmUsage.of(30, 10));
            assertThat(a.flushShared()).isTrue();
            assertThat(b.requestsToday("d/m")).isEqualTo(1);
            assertThat(b.tokensToday("d/m")).isEqualTo(40);
            assertThat(store.get("global_router:d:m:rpd:1970-01-01")).isPresent();
        } finally {
            a.useSharedStore(null, null, null);
            b.useSharedStore(null, null, null);
        }
    }

    @Test
    void theDailyTtlRunsToTheNextReset() {
        assertThat(new DeploymentStats(() -> 1_000L).untilDailyReset())
            .isEqualTo(Duration.ofMillis(86_400_000L - 1_000L));
    }

    @Test
    void inFlightCountsAreTheFleetsSoLeastBusySeesEveryInstance() {
        var store = new InMemorySharedStore(() -> 1_000L);
        DeploymentStats a = instance(store);
        DeploymentStats b = instance(store);
        try {
            a.begin("d/m");
            b.begin("d/m");
            assertThat(a.inFlight("d/m")).isEqualTo(2); // the other instance's request is visible
            b.end("d/m", 5);
            assertThat(a.inFlight("d/m")).isEqualTo(1);
            assertThat(b.inFlight("d/m")).isEqualTo(1);
        } finally {
            a.useSharedStore(null, null, null);
            b.useSharedStore(null, null, null);
        }
    }
}
