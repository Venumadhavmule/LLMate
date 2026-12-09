package com.llmate.routing;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingCacheTest {

    static final class EmbAdapter implements LlmProviderAdapter {
        final List<List<String>> calls = new ArrayList<>();

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.EMBEDDINGS); }

        @Override
        public LlmEmbeddingResponse embed(LlmEmbeddingRequest r) {
            calls.add(r.getInputs());
            return new LlmEmbeddingResponse("a", r.getModel(),
                    r.getInputs().stream().map(s -> new float[] { s.length() }).toList(), LlmUsage.of(r.getInputs().size(), 0));
        }

        @Override public LlmChatResponse chat(LlmChatRequest request) { throw new UnsupportedOperationException(); }
    }

    private static Rig rig(EmbAdapter a, boolean enabled) {
        Rig r = new Rig().configure(p -> p.getCache().setEnabled(enabled));
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    @Test
    void onlyMissingInputsAreSentUpstreamAndResultsKeepTheirOrder() {
        EmbAdapter a = new EmbAdapter();
        Rig r = rig(a, true);
        r.gateway.embed(LlmEmbeddingRequest.of("a", "e1", List.of("aa", "bbbb")));
        LlmEmbeddingResponse res = r.gateway.embed(LlmEmbeddingRequest.of("a", "e1", List.of("cccccc", "aa", "bbbb", "d")));
        assertThat(a.calls).containsExactly(List.of("aa", "bbbb"), List.of("cccccc", "d"));
        assertThat(res.getEmbeddings()).extracting(v -> (int) v[0]).containsExactly(6, 2, 4, 1);
        r.gateway.embed(LlmEmbeddingRequest.of("a", "e1", List.of("aa", "d")));
        assertThat(a.calls).hasSize(2);   // fully cached: no upstream call
    }

    @Test
    void noCachingWhenDisabled() {
        EmbAdapter a = new EmbAdapter();
        Rig r = rig(a, false);
        r.gateway.embed(LlmEmbeddingRequest.of("a", "e1", List.of("aa")));
        r.gateway.embed(LlmEmbeddingRequest.of("a", "e1", List.of("aa")));
        assertThat(a.calls).hasSize(2);
    }

    @Test
    void nonChatResultCarriesGroupAndDuration() {
        Rig r = rig(new EmbAdapter(), false);
        var res = r.gateway.embedWithMeta(LlmEmbeddingRequest.of("a", "e1", List.of("aa")));
        assertThat(res.group()).isEqualTo("e1");
        assertThat(res.durationMs()).isGreaterThanOrEqualTo(0);
    }
}
