package com.llmate.routing;

import com.llmate.store.InMemorySharedStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetsTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    private Budgets budgets() {
        Budgets b = new Budgets(now::get);
        b.set("provider:openai", new Budgets.Limit(10, Duration.ofMinutes(10)));
        return b;
    }

    @Test
    void theWindowResetsWhenItsTtlEnds() {
        Budgets b = budgets();
        b.record("openai", "d", 12);
        assertThat(b.isOver("openai", "d")).isTrue();
        now.addAndGet(600_001);
        assertThat(b.isOver("openai", "d")).isFalse();
    }

    @Test
    void twoInstancesSharingAStoreAddUpTheirSpend() {
        var store = new InMemorySharedStore(now::get);
        Budgets a = budgets(), b = budgets();
        a.useSharedStore(store, Duration.ofSeconds(1), Duration.ofMillis(1));
        b.useSharedStore(store, Duration.ofSeconds(1), Duration.ofMillis(1));
        a.record("openai", "d1", 6);
        b.record("openai", "d2", 6);
        a.flushShared();
        b.flushShared();
        a.record("openai", "d1", 0.5); // an instance sees the others' spend at its next flush (LiteLLM's merge)
        a.flushShared();
        assertThat(a.isOver("openai", "d1")).isTrue();
        assertThat(b.isOver("openai", "d2")).isTrue();
    }

    @Test
    void providerBudgetRoutingIsTheShuffleWithTheAlwaysOnBudgetFilter() {
        assertThat(SelectionStrategy.parse("provider-budget-routing")).isEqualTo(SelectionStrategy.SIMPLE_SHUFFLE);
    }
}
