package com.llmate.routing;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;

class SemanticCacheGatewayTest {

    /** Chat plus an embedder where the prompt text picks the vector. */
    static final class Adapter implements LlmProviderAdapter {
        final List<LlmChatRequest> chats = new ArrayList<>();
        final List<List<String>> embeds = new ArrayList<>();
        boolean embedFails;

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.CHAT, LlmCapability.EMBEDDINGS); }

        @Override
        public LlmChatResponse chat(LlmChatRequest r) {
            chats.add(r);
            return new LlmChatResponse("id", "a", "m",
                    List.of(new LlmChoice(0, LlmMessage.assistant("answer-" + chats.size()), "stop")), LlmUsage.of(1, 1), Instant.now());
        }

        @Override
        public LlmEmbeddingResponse embed(LlmEmbeddingRequest r) {
            if (embedFails) {
                throw new IllegalStateException("down");
            }
            embeds.add(r.getInputs());
            return new LlmEmbeddingResponse("a", r.getModel(), r.getInputs().stream().map(s ->
                    s.contains("weather") ? new float[]{0, 1} : s.contains("hello again") ? new float[]{0.98f, 0.2f}
                            : new float[]{1, 0}).toList(), LlmUsage.of(1, 0));
        }
    }

    private static Rig rig(Adapter a) {
        Rig r = new Rig().configure(p -> {
            p.getCache().setEnabled(true);
            p.getCache().getSemantic().setEnabled(true);
            p.getCache().getSemantic().setEmbeddingModel("a/e1");
            p.getCache().getSemantic().setThreshold(0.95);
        });
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    private static LlmChatRequest req(String text, Double temperature) {
        var b = LlmChatRequest.builder().provider("a").model("m").userMessage(text);
        return (temperature == null ? b : b.temperature(temperature)).build();
    }

    @Test
    void similarPromptIsServedFromTheSemanticCache() {
        Adapter a = new Adapter();
        Rig r = rig(a);
        assertThat(r.gateway.chat(req("hello", null)).isCacheHit()).isFalse();
        LlmChatResponse hit = r.gateway.chat(req("hello again", null));
        assertThat(hit.isCacheHit()).isTrue();
        assertThat(hit.getSemanticSimilarity()).isBetween(0.95, 1.0);
        assertThat(hit.firstContent()).isEqualTo("answer-1");
        assertThat(hit.getCost()).isEqualTo(0.0);
        assertThat(a.chats).hasSize(1);
    }

    @Test
    void dissimilarPromptAndOtherParametersMiss() {
        Adapter a = new Adapter();
        Rig r = rig(a);
        r.gateway.chat(req("hello", null));
        assertThat(r.gateway.chat(req("weather", null)).isCacheHit()).isFalse();
        assertThat(r.gateway.chat(req("hello again", 0.2)).isCacheHit()).isFalse();   // other scope (temperature)
        assertThat(a.chats).hasSize(3);
    }

    @Test
    void exactHitDoesNotEmbed() {
        Adapter a = new Adapter();
        Rig r = rig(a);
        r.gateway.chat(req("hello", null));
        int embeds = a.embeds.size();
        assertThat(r.gateway.chat(req("hello", null)).getSemanticSimilarity()).isNull();
        assertThat(a.embeds).hasSize(embeds);
    }

    @Test
    void embeddingFailureFallsBackToACallWithoutFailingTheRequest() {
        Adapter a = new Adapter();
        a.embedFails = true;
        Rig r = rig(a);
        assertThat(r.gateway.chat(req("hello", null)).firstContent()).isEqualTo("answer-1");
        assertThat(r.gateway.chat(req("hello again", null)).isCacheHit()).isFalse();
    }
}
