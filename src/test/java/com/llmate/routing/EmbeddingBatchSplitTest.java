package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmUsage;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.Deployment;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** {@code split-oversized-batches}: a batch above every deployment's {@code max-batch-size} is sent in chunks, in order. */
class EmbeddingBatchSplitTest {

    /** Embeds each input as the vector {length}; records the size of every call it receives. */
    static final class EmbedAdapter implements LlmProviderAdapter {
        final String id;
        final List<Integer> batches = new ArrayList<>();

        EmbedAdapter(String id) {
            this.id = id;
        }

        @Override
        public String providerId() {
            return id;
        }

        @Override
        public Set<LlmCapability> capabilities() {
            return Set.of(LlmCapability.EMBEDDINGS);
        }

        @Override
        public LlmChatResponse chat(LlmChatRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
            batches.add(request.getInputs().size());
            List<float[]> vectors = new ArrayList<>();
            for (String s : request.getInputs()) {
                vectors.add(new float[] { s.length() });
            }
            return new LlmEmbeddingResponse(id, request.getModel(), vectors, LlmUsage.of(request.getInputs().size(), 0));
        }
    }

    private static final class Factory implements ProviderClientFactory {
        final Map<String, EmbedAdapter> made = new ConcurrentHashMap<>();

        @Override
        public String providerType() {
            return "openai-compatible";
        }

        @Override
        public LlmProviderAdapter create(Deployment d) {
            return made.computeIfAbsent(d.id(), EmbedAdapter::new);
        }
    }

    private static com.llmate.gateway.LlmGateway gateway(boolean split, Factory factory) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setSplitOversizedBatches(split);
        for (String id : List.of("e-a", "e-b")) {
            var e = new LlmateProperties.ModelEntry();
            e.setName("emb");
            e.setModel("m");
            e.setApiKey("k");
            e.setBaseUrl("http://x");
            e.setMaxBatchSize(2);
            props.getModelList().add(e);
        }
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        return new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
    }

    @Test
    void anOversizedBatchIsChunkedAndMergedInOrder() {
        Factory f = new Factory();
        var gw = gateway(true, f);
        var res = gw.embed(LlmEmbeddingRequest.of(null, "emb", List.of("a", "bb", "ccc", "dddd", "eeeee")));
        assertThat(res.getEmbeddings()).hasSize(5);
        assertThat(res.getEmbeddings().get(0)[0]).isEqualTo(1f);
        assertThat(res.getEmbeddings().get(2)[0]).isEqualTo(3f);
        assertThat(res.getEmbeddings().get(4)[0]).isEqualTo(5f);
        assertThat(res.getUsage().getPromptTokens()).isEqualTo(5);
        assertThat(f.made.values()).allSatisfy(a -> assertThat(a.batches).allSatisfy(n -> assertThat(n).isLessThanOrEqualTo(2)));
        assertThat(f.made.values().stream().mapToInt(a -> a.batches.stream().mapToInt(Integer::intValue).sum()).sum())
            .isEqualTo(5);
    }

    @Test
    void withoutTheOptionTheOversizedBatchIsRefused() {
        Factory f = new Factory();
        var gw = gateway(false, f);
        assertThatThrownBy(() -> gw.embed(LlmEmbeddingRequest.of(null, "emb", List.of("a", "b", "c"))))
            .isInstanceOf(com.llmate.exception.LlmException.class);
    }
}
