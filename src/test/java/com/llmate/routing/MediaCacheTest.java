package com.llmate.routing;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;

class MediaCacheTest {

    static final class MediaAdapter implements LlmProviderAdapter {
        final AtomicInteger images = new AtomicInteger();
        final AtomicInteger speeches = new AtomicInteger();

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.IMAGE_GENERATION, LlmCapability.AUDIO_TTS); }
        @Override public LlmImageResponse generateImage(LlmImageRequest r) {
            images.incrementAndGet();
            return new LlmImageResponse("a", r.getModel(), List.of(new LlmImageResponse.GeneratedImage("u", null, null)), null);
        }
        @Override public LlmTtsResponse textToSpeech(LlmTtsRequest r) {
            speeches.incrementAndGet();
            return new LlmTtsResponse("a", r.getModel(), new byte[] {1, 2}, "mp3");
        }
        @Override public LlmChatResponse chat(LlmChatRequest request) { throw new UnsupportedOperationException(); }
    }

    private static Rig rig(MediaAdapter a, String... listed) {
        Rig r = new Rig().configure(p -> {
            p.getCache().setEnabled(true);
            p.getCache().getSupportedCallTypes().addAll(List.of(listed));
        });
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    @Test
    void imagesAndSpeechAreCachedWhenListedAndKeyedByParameters() {
        MediaAdapter a = new MediaAdapter();
        Rig r = rig(a, "images", "speech");
        var img = LlmImageRequest.of("a", "m", "a cat");
        r.gateway.generateImageWithMeta(img);
        assertThat(r.gateway.generateImageWithMeta(img).servedBy()).isEqualTo("cache");
        var big = LlmImageRequest.of("a", "m", "a cat");
        big.setSize("512x512");
        r.gateway.generateImageWithMeta(big);
        assertThat(a.images.get()).isEqualTo(2);

        var tts = LlmTtsRequest.of("a", "hello");
        r.gateway.textToSpeechWithMeta(tts);
        var second = r.gateway.textToSpeechWithMeta(tts);
        assertThat(second.servedBy()).isEqualTo("cache");
        assertThat(a.speeches.get()).isEqualTo(1);
    }

    @Test
    void notCachedUnlessListed() {
        MediaAdapter a = new MediaAdapter();
        Rig r = rig(a);
        r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "m", "x"));
        r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "m", "x"));
        r.gateway.textToSpeechWithMeta(LlmTtsRequest.of("a", "x"));
        r.gateway.textToSpeechWithMeta(LlmTtsRequest.of("a", "x"));
        assertThat(a.images.get()).isEqualTo(2);
        assertThat(a.speeches.get()).isEqualTo(2);
    }
}
