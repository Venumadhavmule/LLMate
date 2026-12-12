package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Image, TTS, transcription and moderation go through the retry / fallback loop too. */
class OtherOpsCallLoopTest {

    static final class Adapter implements LlmProviderAdapter {
        final String id;
        int failures;
        long sleepMs;
        final List<String> calls = new ArrayList<>();

        Adapter(String id, int failures) { this.id = id; this.failures = failures; }

        @Override public String providerId() { return id; }
        @Override public Set<LlmCapability> capabilities() {
            return Set.of(LlmCapability.IMAGE_GENERATION, LlmCapability.AUDIO_TTS,
                    LlmCapability.AUDIO_TRANSCRIPTION, LlmCapability.MODERATION);
        }
        private void hit(String op, String model) {
            calls.add(op + ":" + id + "/" + model);
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failures-- > 0) {
                throw new LlmProviderException(id, "boom", 503, LlmFailureKind.SERVICE_UNAVAILABLE, null, null);
            }
        }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmImageResponse generateImage(LlmImageRequest r) {
            hit("image", r.getModel());
            return LlmImageResponse.builder().provider(id).model(r.getModel()).images(List.of()).build();
        }
        @Override public LlmTtsResponse textToSpeech(LlmTtsRequest r) {
            hit("tts", r.getModel());
            return LlmTtsResponse.builder().provider(id).model(r.getModel()).audio(new byte[0]).build();
        }
        @Override public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest r) {
            hit("stt", r.getModel());
            return LlmTranscriptionResponse.builder().provider(id).model(r.getModel()).text("t").build();
        }
        @Override public LlmModerationResponse moderate(LlmModerationRequest r) {
            hit("mod", r.getModel());
            return LlmModerationResponse.builder().provider(id).model(r.getModel()).build();
        }
    }

    private static Rig rig(Adapter... a) {
        Rig r = new Rig().configure(p -> {
            p.getRouting().getFallbackChains().put("voice", List.of("b/tts2"));
            p.getRouting().getFallbackChains().put("stt", List.of("b/w2"));
        });
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    @Test
    void imageIsRetried() {
        Adapter a = new Adapter("a", 2);
        Rig r = rig(a);
        r.gateway.generateImage(LlmImageRequest.of("a", "img1", "cat"));
        assertThat(a.calls).containsExactly("image:a/img1", "image:a/img1", "image:a/img1");
        assertThat(r.sleeps).hasSize(2);
    }

    @Test
    void ttsFailsOverToTheChain() {
        Adapter a = new Adapter("a", 99);
        Adapter b = new Adapter("b", 0);
        Rig r = rig(a, b);
        r.props.getRouting().getAliases().put("voice", "a/tts1");
        LlmTtsResponse res = r.gateway.textToSpeech(
                new LlmTtsRequest(null, "voice", "hello", null, null, null));
        assertThat(res.getProvider()).isEqualTo("b");
        assertThat(b.calls).containsExactly("tts:b/tts2");
    }

    @Test
    void routingMetaReportsServedByDepthAndRetries() {
        Adapter a = new Adapter("a", 1);
        Rig r = rig(a);
        var res = r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "img1", "cat"));
        assertThat(res.servedBy()).isEqualTo("a/img1");
        assertThat(res.fallbackDepth()).isZero();
        assertThat(res.retries()).isEqualTo(1);

        Adapter a2 = new Adapter("a", 99);
        Adapter b = new Adapter("b", 0);
        Rig r2 = rig(a2, b);
        r2.props.getRouting().getAliases().put("voice", "a/tts1");
        var tts = r2.gateway.textToSpeechWithMeta(new LlmTtsRequest(null, "voice", "hello", null, null, null));
        assertThat(tts.servedBy()).isEqualTo("b/tts2");
        assertThat(tts.fallbackDepth()).isEqualTo(1);
    }

    @Test
    void transcriptionIsRetriedThenFailsOver() {
        Adapter a = new Adapter("a", 99);
        Adapter b = new Adapter("b", 0);
        Rig r = rig(a, b);
        r.props.getRouting().getAliases().put("stt", "a/w1");
        LlmTranscriptionResponse res = r.gateway.transcribe(LlmTranscriptionRequest.builder()
                .model("stt").audioResource(new ByteArrayResource(new byte[0])).build());
        assertThat(res.getProvider()).isEqualTo("b");
        assertThat(a.calls).hasSizeGreaterThan(1); // retried on a before leaving it
    }

    @Test
    void moderationErrorSurfacesWhenNoFallbackExists() {
        Adapter a = new Adapter("a", 99);
        Rig r = rig(a);
        assertThatThrownBy(() -> r.gateway.moderate(LlmModerationRequest.of("a", "x")))
                .isInstanceOf(LlmProviderException.class);
    }

    @Test
    void numRetriesOverrideZeroDisablesRetry() {
        Adapter a = new Adapter("a", 1);
        Rig r = rig(a);
        assertThatThrownBy(() -> r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "img1", "cat"), 0))
                .isInstanceOf(com.llmate.exception.LlmException.class);
        assertThat(a.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    @Test
    void timeoutOnNonChatIsATypedTimeoutAndRetried() {
        Adapter a = new Adapter("a", 0);
        a.sleepMs = 5000;
        Rig r = rig(a);
        assertThatThrownBy(() -> r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "img1", "cat"), 1, 0.1))
                .isInstanceOf(com.llmate.exception.LlmException.class)
                .satisfies(e -> assertThat(((com.llmate.exception.LlmException) e).failureKind())
                        .isEqualTo(LlmFailureKind.TIMEOUT));
        assertThat(a.calls).hasSize(2);
    }

    @Test
    void numRetriesOverrideRaisesBudget() {
        Adapter a = new Adapter("a", 5);
        Rig r = rig(a);
        var res = r.gateway.generateImageWithMeta(LlmImageRequest.of("a", "img1", "cat"), 5);
        assertThat(res.retries()).isEqualTo(5);
        assertThat(a.calls).hasSize(6);
    }
}
