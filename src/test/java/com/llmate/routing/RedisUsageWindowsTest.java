package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmUsage;
import com.llmate.store.JedisSharedStore;
import java.time.Duration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Two instances on one Redis see the same itpm / otpm / rpd / tpd counters. Skipped unless {@code LLMATE_TEST_REDIS} is
 * set (see tools/redis/up.sh), like {@code JedisSharedStoreTest}.
 */
class RedisUsageWindowsTest {

    @Test
    void twoInstancesOnOneRedisShareTheUsageWindows() {
        String url = System.getenv("LLMATE_TEST_REDIS");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "LLMATE_TEST_REDIS not set");
        String key = "usage-test-" + System.nanoTime() + "/m";
        try (JedisSharedStore one = JedisSharedStore.fromUrl(url); JedisSharedStore two = JedisSharedStore.fromUrl(url)) {
            Assumptions.assumeTrue(one.ping(), "Redis not reachable at " + url);
            DeploymentStats a = new DeploymentStats();
            DeploymentStats b = new DeploymentStats();
            a.trackDaily(key);
            a.useSharedStore(one, Duration.ofMinutes(10), Duration.ZERO);
            b.useSharedStore(two, Duration.ofMinutes(10), Duration.ZERO);
            try {
                a.begin(key);
                a.addUsage(key, LlmUsage.of(100, 20));
                assertThat(a.flushShared()).isTrue();
                assertThat(b.inputTokensLastMinute(key)).isEqualTo(100);
                assertThat(b.outputTokensLastMinute(key)).isEqualTo(20);
                assertThat(b.requestsToday(key)).isEqualTo(1);
                assertThat(b.tokensToday(key)).isEqualTo(120);
            } finally {
                a.useSharedStore(null, null, null);
                b.useSharedStore(null, null, null);
            }
        }
    }
}
