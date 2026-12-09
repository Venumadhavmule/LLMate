package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.Cell;
import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.store.InMemorySharedStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveCellsTest {

    private final long[] now = {0};
    private final InMemorySharedStore store = new InMemorySharedStore(() -> now[0]);
    private final Cell prior = new Cell(5, 5);
    private static final RequestType T = RequestType.WRITING;

    private AdaptiveCells cells(com.llmate.store.SharedStore s) {
        return new AdaptiveCells("r", s, Duration.ofSeconds(10), () -> now[0]);
    }

    @Test
    void localUpdatesApplyAtOnceAndReachTheStoreOnFlush() {
        AdaptiveCells c = cells(store);
        assertThat(c.record(T, "m", prior, 1, 0)).isTrue();
        assertThat(c.record(T, "m", prior, 0, 1.5)).isTrue();
        assertThat(c.cell(T, "m", prior)).isEqualTo(new Cell(6, 6.5));
        assertThat(store.get("adaptive_router:r:writing:m:alpha")).isEmpty(); // not flushed yet
        now[0] += 10_000;
        assertThat(c.cell(T, "m", prior)).isEqualTo(new Cell(6, 6.5)); // read triggers the flush
        assertThat(store.get("adaptive_router:r:writing:m:alpha")).contains("1");
        assertThat(store.get("adaptive_router:r:writing:m:beta")).contains("1.5");
    }

    @Test
    void instancesLearnFromEachOtherThroughTheStore() {
        AdaptiveCells a = cells(store);
        AdaptiveCells b = cells(store);
        b.watch(T, "m");
        a.record(T, "m", prior, 2, 0);
        now[0] += 10_000;
        a.flush();
        assertThat(b.cell(T, "m", prior)).isEqualTo(new Cell(7, 5)); // flush on read picks the fleet's total up
        b.record(T, "m", prior, 0, 1);
        b.flush();
        now[0] += 10_000;
        assertThat(a.cell(T, "m", prior)).isEqualTo(new Cell(7, 6));
    }

    @Test
    void theSampleCapDropsAnUpdateAndAStoreFailureKeepsTheBatch() {
        AdaptiveCells c = cells(store);
        assertThat(c.record(T, "m", new Cell(100, 99.5), 1, 0)).isFalse();
        assertThat(c.record(T, "m", prior, 0, 0)).isFalse();

        var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
        com.llmate.store.SharedStore flaky = (com.llmate.store.SharedStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{com.llmate.store.SharedStore.class}, (p, m, args) -> {
                    if (failing.get() && m.getName().equals("increment")) throw new IllegalStateException("down");
                    return m.invoke(store, args);
                });
        AdaptiveCells f = cells(flaky);
        f.record(T, "x", prior, 1, 0);
        f.flush();
        assertThat(f.cell(T, "x", prior)).isEqualTo(new Cell(6, 5)); // still counted locally
        failing.set(false);
        f.flush();
        assertThat(store.get("adaptive_router:r:writing:x:alpha")).contains("1");
    }

    @Test
    void withoutAStoreDeltasStayInProcess() {
        AdaptiveCells c = cells(null);
        c.record(T, "m", prior, 1, 1);
        now[0] += 10_000;
        c.flush();
        assertThat(c.cell(T, "m", prior)).isEqualTo(new Cell(6, 6));
    }
}
