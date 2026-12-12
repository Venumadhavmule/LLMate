package com.llmate.routing;

import com.llmate.cache.InMemoryResponseCache;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

class ResponseCacheTest {

    private static Rig rig(FakeAdapter a, String mode) {
        return new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getCache().setEnabled(true);
            p.getCache().setMode(mode);
        }).build(a);
    }

    private static LlmChatRequest req(String text, Map<String, Object> opts) {
        return LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage(text).providerOptions(opts).build();
    }

    @Test
    void secondIdenticalCallIsServedFromTheCacheWithZeroCost() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("hello");
        Rig r = rig(a, "default-on");
        LlmChatResponse first = r.gateway.chat(req("hi", Map.of()));
        LlmChatResponse second = r.gateway.chat(req("hi", Map.of()));
        assertThat(a.calls).hasSize(1);
        assertThat(first.isCacheHit()).isFalse();
        assertThat(second.isCacheHit()).isTrue();
        assertThat(second.getCost()).isEqualTo(0.0);
        assertThat(second.firstContent()).isEqualTo("hello");
        r.gateway.chat(req("other", Map.of()));
        assertThat(a.calls).hasSize(2);
    }

    @Test
    void noCacheSkipsTheReadAndNoStoreSkipsTheWrite() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("x");
        Rig r = rig(a, "default-on");
        r.gateway.chat(req("q", Map.of("cache", Map.of("no-store", true))));
        r.gateway.chat(req("q", Map.of()));          // nothing stored: miss, stores
        r.gateway.chat(req("q", Map.of("cache", Map.of("no-cache", true)))); // read skipped
        assertThat(a.calls).hasSize(3);
        assertThat(r.gateway.chat(req("q", Map.of())).isCacheHit()).isTrue();
    }

    @Test
    void defaultOffNeedsUseAndNamespaceSeparatesEntries() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("x");
        Rig r = rig(a, "default-off");
        r.gateway.chat(req("q", Map.of()));
        r.gateway.chat(req("q", Map.of()));
        assertThat(a.calls).hasSize(2);
        r.gateway.chat(req("q", Map.of("cache", Map.of("use", true, "namespace", "a"))));
        r.gateway.chat(req("q", Map.of("cache", Map.of("use", true, "namespace", "b"))));
        assertThat(a.calls).hasSize(4);
        assertThat(r.gateway.chat(req("q", Map.of("cache", Map.of("use", true, "namespace", "a")))).isCacheHit()).isTrue();
    }

    @Test
    void disabledByDefault() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("x");
        Rig r = new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
        }).build(a);
        r.gateway.chat(req("q", Map.of()));
        r.gateway.chat(req("q", Map.of()));
        assertThat(a.calls).hasSize(2);
    }

    @Test
    void ttlExpiryAndSMaxAgeAndLruEviction() {
        AtomicLong now = new AtomicLong(0);
        InMemoryResponseCache c = new InMemoryResponseCache<LlmChatResponse>(2, now::get, LlmChatResponse::copy);
        LlmChatResponse resp = ok("openai", "x");
        c.put("a", resp, Duration.ofSeconds(10));
        now.set(5_000);
        assertThat(c.get("a", null)).isPresent();
        assertThat(c.get("a", Duration.ofSeconds(2))).isEmpty();   // older than s-maxage
        now.set(11_000);
        assertThat(c.get("a", null)).isEmpty();                    // expired
        c.put("a", resp, Duration.ofHours(1));
        c.put("b", resp, Duration.ofHours(1));
        c.get("a", null);
        c.put("c", resp, Duration.ofHours(1));                     // evicts b (least recently used)
        assertThat(c.get("b", null)).isEmpty();
        assertThat(c.size()).isEqualTo(2);
    }

    @Test
    void streamIsStoredWhenItCompletesAndReplayedAsChunks() {
        int[] calls = {0};
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> {
            calls[0]++;
            return reactor.core.publisher.Flux.just(
                    com.llmate.model.LlmStreamChunk.token("s", "openai", "m", "Hel"),
                    com.llmate.model.LlmStreamChunk.token("s", "openai", "m", "lo"),
                    com.llmate.model.LlmStreamChunk.done("s", "openai", "m", null));
        });
        Rig r = new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getCache().setEnabled(true);
            p.getCache().setSupportedCallTypes(new java.util.LinkedHashSet<>(java.util.List.of("chat", "stream")));
        }).build(a);
        var first = r.gateway.chatStreamPlan(req("hi", Map.of())).flux().collectList().block();
        assertThat(first).hasSize(3);
        var plan = r.gateway.chatStreamPlan(req("hi", Map.of()));
        var second = plan.flux().collectList().block();
        assertThat(calls[0]).isEqualTo(1);
        assertThat(plan.primary()).isEqualTo("cache");
        assertThat(second.stream().map(c -> c.getDeltaContent()).collect(java.util.stream.Collectors.joining())).isEqualTo("Hello");
        assertThat(second.get(second.size() - 1).isFinished()).isTrue();
        // the blocking call shares the entry
        assertThat(r.gateway.chat(req("hi", Map.of())).isCacheHit()).isTrue();
    }

    @Test
    void streamIsNotCachedUnlessTheCallTypeIsListed() {
        int[] calls = {0};
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> {
            calls[0]++;
            return reactor.core.publisher.Flux.just(com.llmate.model.LlmStreamChunk.token("s", "openai", "m", "x"),
                    com.llmate.model.LlmStreamChunk.done("s", "openai", "m", null));
        });
        Rig r = rig(a, "default-on");
        r.gateway.chatStreamPlan(req("hi", Map.of())).flux().blockLast();
        r.gateway.chatStreamPlan(req("hi", Map.of())).flux().blockLast();
        assertThat(calls[0]).isEqualTo(2);
    }
}
