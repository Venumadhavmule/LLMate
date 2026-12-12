package com.llmate.routing;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;

class ModerationCacheTest {

    static class ModAdapter implements LlmProviderAdapter {
        final AtomicInteger calls = new AtomicInteger();

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.MODERATION); }
        @Override public LlmModerationResponse moderate(LlmModerationRequest r) {
            calls.incrementAndGet();
            return new LlmModerationResponse("a", r.getModel(), true, null, null);
        }
        @Override public LlmChatResponse chat(LlmChatRequest request) { throw new UnsupportedOperationException(); }
    }

    private static Rig rig(ModAdapter a, boolean listed) {
        Rig r = new Rig().configure(p -> {
            p.getCache().setEnabled(true);
            if (listed) {
                p.getCache().getSupportedCallTypes().add("moderation");
            }
        });
        r.registry = new com.llmate.provider.ProviderRegistry(java.util.List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                java.util.List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    @Test
    void moderationIsCachedOnlyWhenListedInSupportedCallTypes() {
        ModAdapter a = new ModAdapter();
        Rig r = rig(a, true);
        var req = new LlmModerationRequest("a", "m1", "hello");
        r.gateway.moderateWithMeta(req);
        var second = r.gateway.moderateWithMeta(req);
        assertThat(a.calls.get()).isEqualTo(1);
        assertThat(second.servedBy()).isEqualTo("cache");

        ModAdapter b = new ModAdapter();
        Rig r2 = rig(b, false);
        r2.gateway.moderateWithMeta(req);
        r2.gateway.moderateWithMeta(req);
        assertThat(b.calls.get()).isEqualTo(2);
    }

    @Test
    void nonChatResultsCarryTheCacheKeyOnMissAndOnHit() {
        Rig r = rig(new ModAdapter(), true);
        var req = new LlmModerationRequest("a", "m1", "hello");
        var miss = r.gateway.moderateWithMeta(req);
        var hit = r.gateway.moderateWithMeta(req);
        assertThat(miss.cacheKey()).isNotBlank();
        assertThat(hit.cacheKey()).isEqualTo(miss.cacheKey());
        assertThat(hit.servedBy()).isEqualTo("cache");
    }

    @Test
    void withTheSharedStoreOneInstanceServesWhatAnotherComputed() {
        String url = System.getenv("LLMATE_TEST_REDIS");
        com.llmate.store.SharedStore shared = url != null && !url.isBlank()
                ? com.llmate.store.JedisSharedStore.fromUrl(url) : new com.llmate.store.InMemorySharedStore();
        ModAdapter a = new ModAdapter();
        ModAdapter b = new ModAdapter();
        Rig ra = rig(a, true);
        Rig rb = rig(b, true);
        ra.props.getCache().setType("store");
        rb.props.getCache().setType("store");
        ra.gateway.useSharedStore(shared);
        rb.gateway.useSharedStore(shared);
        var req = new LlmModerationRequest("a", "m1", "hello " + java.util.UUID.randomUUID());
        var first = ra.gateway.moderateWithMeta(req);
        var second = rb.gateway.moderateWithMeta(req);
        assertThat(a.calls.get()).isEqualTo(1);
        assertThat(b.calls.get()).isZero();
        assertThat(second.servedBy()).isEqualTo("cache");
        assertThat(second.cacheKey()).isEqualTo(first.cacheKey());
        assertThat(second.value().isFlagged()).isTrue();
    }

    @Test
    void aCooledPrimaryIsSkippedOnNonChatCallsToo() {
        ModAdapter a = new ModAdapter();
        ModAdapter b = new ModAdapter() { @Override public String providerId() { return "b"; } };
        Rig r = new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getFallbackChains().put("*", java.util.List.of("b/m1"));
        });
        r.registry = new com.llmate.provider.ProviderRegistry(java.util.List.of(a, b));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                java.util.List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        r.gateway.cooldowns().onFailure("a/m1", new com.llmate.exception.LlmRateLimitException("x"));
        var res = r.gateway.moderateWithMeta(new LlmModerationRequest("a", "m1", "hello"));
        assertThat(a.calls.get()).isZero();
        assertThat(b.calls.get()).isEqualTo(1);
        assertThat(res.servedBy()).isEqualTo("b/m1");
    }
}
