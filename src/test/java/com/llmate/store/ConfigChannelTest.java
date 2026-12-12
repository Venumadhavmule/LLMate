package com.llmate.store;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigChannelTest {

    private static void waitFor(List<String> got, int n) throws InterruptedException {
        for (int i = 0; i < 100 && got.size() < n; i++) {
            Thread.sleep(20);
        }
    }

    @Test
    void aStoreWithPubSubPushesTheChangeToAnotherInstance() throws Exception {
        var store = new InMemorySharedStore();
        var got = new CopyOnWriteArrayList<String>();
        try (var a = new ConfigChannel(store); var b = new ConfigChannel(store)) {
            b.listen(got::add, Duration.ofSeconds(60));
            a.publish("reload");
            waitFor(got, 1);
        }
        assertThat(got).containsExactly("reload");
    }

    @Test
    void aStoreWithoutPubSubIsPolledAndEachChangeIsSeenOnce() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:cc" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        var store = new JdbcSharedStore(ds);
        assertThat(store.capabilities()).doesNotContain(SharedStore.Capability.PUB_SUB);
        var got = new CopyOnWriteArrayList<String>();
        try (var a = new ConfigChannel(store); var b = new ConfigChannel(store)) {
            a.publish("before");              // published before b listens: not delivered
            b.listen(got::add, Duration.ofMillis(30));
            a.publish("v1");
            waitFor(got, 1);
            Thread.sleep(120);                // further polls do not replay it
            a.publish("v2");
            waitFor(got, 2);
        }
        assertThat(got).containsExactly("v1", "v2");
    }
}
