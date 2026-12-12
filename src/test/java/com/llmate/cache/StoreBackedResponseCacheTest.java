package com.llmate.cache;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.model.*;
import com.llmate.store.InMemorySharedStore;
import com.llmate.store.SharedStore;
import com.llmate.store.SharedStoreException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class StoreBackedResponseCacheTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final InMemorySharedStore store = new InMemorySharedStore(now::get);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private <V> StoreBackedResponseCache<V> cache(Class<V> t) {
        return new StoreBackedResponseCache<>(store, mapper, t, "cache:", 4_000_000, now::get);
    }

    @Test
    void aChatResponseSurvivesTheRoundTripAndIsSharedByAnotherCacheOnTheSameStore() {
        LlmChatResponse r = LlmChatResponse.builder().id("1").provider("a").model("m")
                .usage(new LlmUsage(3, 4, 7)).createdAt(Instant.parse("2026-12-08T10:00:00Z"))
                .choices(List.of(new LlmChoice(0, LlmMessage.assistant("hello"), "stop"))).build();
        cache(LlmChatResponse.class).put("k", r, Duration.ofMinutes(1));
        var back = cache(LlmChatResponse.class).get("k", null).orElseThrow();
        assertThat(back.getChoices().get(0).getMessage().getContent()).isEqualTo("hello");
        assertThat(back.getUsage().getTotalTokens()).isEqualTo(7);
        assertThat(back.getCreatedAt()).isEqualTo(Instant.parse("2026-12-08T10:00:00Z"));
    }

    @Test
    void embeddingsModerationImagesAndSpeechRoundTrip() {
        cache(float[].class).put("e", new float[]{1.5f, -2f}, Duration.ofMinutes(1));
        assertThat(cache(float[].class).get("e", null).orElseThrow()).containsExactly(1.5f, -2f);
        cache(LlmModerationResponse.class).put("m", new LlmModerationResponse("a", "m", true,
                java.util.Map.of("x", true), java.util.Map.of("x", 0.9)), Duration.ofMinutes(1));
        assertThat(cache(LlmModerationResponse.class).get("m", null).orElseThrow().isFlagged()).isTrue();
        cache(LlmTtsResponse.class).put("t", new LlmTtsResponse("a", "m", new byte[]{1, 2, 3}, "mp3"), Duration.ofMinutes(1));
        assertThat(cache(LlmTtsResponse.class).get("t", null).orElseThrow().getAudio()).containsExactly(1, 2, 3);
        cache(LlmImageResponse.class).put("i", new LlmImageResponse("a", "m", List.of(), Instant.EPOCH), Duration.ofMinutes(1));
        assertThat(cache(LlmImageResponse.class).get("i", null)).isPresent();
    }

    @Test
    void maxAgeIsServedFromTheStoredTimestampAndTtlFromTheStore() {
        var c = cache(float[].class);
        c.put("e", new float[]{1f}, Duration.ofSeconds(60));
        now.addAndGet(10_000);
        assertThat(c.get("e", Duration.ofSeconds(5))).isEmpty();
        assertThat(c.get("e", Duration.ofSeconds(30))).isPresent();
        now.addAndGet(60_000);
        assertThat(c.get("e", null)).isEmpty();
    }

    @Test
    void aBrokenOrOversizedOrUnreachableEntryIsAMissNeverAnError() {
        store.set("cache:bad", "{not json", null);
        assertThat(cache(float[].class).get("bad", null)).isEmpty();
        new StoreBackedResponseCache<>(store, mapper, float[].class, "cache:", 10, now::get)
                .put("big", new float[]{1, 2, 3, 4, 5}, Duration.ofMinutes(1));
        assertThat(store.get("cache:big")).isEmpty();
        SharedStore down = new InMemorySharedStore() {
            @Override public java.util.Optional<String> get(String k) { throw new SharedStoreException("down", false); }
            @Override public void set(String k, String v, Duration t) { throw new SharedStoreException("down", false); }
        };
        var c = new StoreBackedResponseCache<>(down, mapper, float[].class, "", 1000, now::get);
        c.put("k", new float[]{1}, Duration.ofMinutes(1));
        assertThat(c.get("k", null)).isEmpty();
    }
}
