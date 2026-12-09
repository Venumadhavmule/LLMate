package com.llmate.store;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the contract on a real Redis; skipped unless {@code LLMATE_TEST_REDIS} is set (see tools/redis/up.sh). */
class JedisSharedStoreTest extends SharedStoreContract {

    private static JedisSharedStore store;

    @BeforeAll
    static void connect() {
        String url = System.getenv("LLMATE_TEST_REDIS");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "LLMATE_TEST_REDIS not set");
        store = JedisSharedStore.fromUrl(url);
        Assumptions.assumeTrue(store.ping(), "Redis not reachable at " + url);
    }

    @AfterAll
    static void disconnect() {
        if (store != null) {
            store.close();
        }
    }

    @Override
    protected SharedStore store() {
        return store;
    }

    @Test
    void twoInstancesOnOneRedisSeeTheSameState() {
        try (JedisSharedStore other = JedisSharedStore.fromUrl(System.getenv("LLMATE_TEST_REDIS"))) {
            String k = "contract:two:" + java.util.UUID.randomUUID();
            store.increment(k, 2, java.time.Duration.ofSeconds(30));
            assertThat(other.increment(k, 1, java.time.Duration.ofSeconds(30))).isEqualTo(3);
        }
    }

    @Test
    void anOutageIsReportedAsASharedStoreException() {
        try (JedisSharedStore dead = JedisSharedStore.fromUrl("redis://localhost:1")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> dead.get("k"))
                    .isInstanceOf(SharedStoreException.class);
            assertThat(dead.ping()).isFalse();
        }
    }
}
