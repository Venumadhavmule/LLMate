package com.llmate.cache;

import com.llmate.model.LlmChatResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class InMemorySemanticCacheTest {

    long[] now = {0};

    private InMemorySemanticCache cache(int max) {
        return new InMemorySemanticCache(max, () -> now[0]);
    }

    private static LlmChatResponse resp(String id) {
        LlmChatResponse r = new LlmChatResponse();
        r.setId(id);
        return r;
    }

    @Test
    void nearestAboveThresholdWins() {
        InMemorySemanticCache c = cache(10);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofSeconds(10));
        c.store("s", new float[]{0.9f, 0.3f}, resp("b"), Duration.ofSeconds(10));
        var hit = c.lookup("s", new float[]{1, 0.2f}, 0.9).orElseThrow();
        assertThat(hit.response().getId()).isEqualTo("b");
        assertThat(hit.similarity()).isBetween(0.98, 1.0);
    }

    @Test
    void belowThresholdAndOtherScopeAreMisses() {
        InMemorySemanticCache c = cache(10);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofSeconds(10));
        assertThat(c.lookup("s", new float[]{0, 1}, 0.5)).isEmpty();
        assertThat(c.lookup("other", new float[]{1, 0}, 0.5)).isEmpty();
        assertThat(c.lookup("s", new float[]{1, 0, 0}, 0.5)).isEmpty();   // other dimension
    }

    @Test
    void expiredEntriesAreDroppedAndTheOldestIsEvicted() {
        InMemorySemanticCache c = cache(2);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofMillis(100));
        now[0] = 100;
        assertThat(c.lookup("s", new float[]{1, 0}, 0.5)).isEmpty();
        assertThat(c.size()).isZero();
        c.store("s", new float[]{1, 0}, resp("x"), Duration.ofSeconds(1));
        c.store("s", new float[]{0, 1}, resp("y"), Duration.ofSeconds(1));
        c.store("s", new float[]{1, 1}, resp("z"), Duration.ofSeconds(1));
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.lookup("s", new float[]{1, 0}, 0.99)).isEmpty();      // x evicted
    }
}
