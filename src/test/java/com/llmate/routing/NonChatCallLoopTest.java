package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.llmate.routing.RouterTestSupport.Rig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Embeddings and moderation now go through the same retry / fallback loop as chat. */
class NonChatCallLoopTest {

    /** Embedding + moderation adapter failing a scripted number of times. */
    static final class OpAdapter implements LlmProviderAdapter {
        final String id;
        final Set<LlmCapability> caps;
        int failures;
        final List<String> models = new ArrayList<>();

        OpAdapter(String id, int failures, LlmCapability... caps) {
            this.id = id;
            this.failures = failures;
            this.caps = Set.of(caps);
        }

        @Override public String providerId() { return id; }
        @Override public Set<LlmCapability> capabilities() { return caps; }

        @Override
        public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
            models.add(request.getProvider() + "/" + request.getModel());
            if (failures-- > 0) {
                throw new LlmProviderException(id, "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null);
            }
            return new LlmEmbeddingResponse(id, request.getModel(), List.of(new float[] { 1f }), LlmUsage.empty());
        }

        @Override
        public LlmChatResponse chat(LlmChatRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    private static Rig rig(OpAdapter... a) {
        Rig r = new Rig().configure(p -> p.getRouting().getFallbackChains().put("emb", List.of("b/e2")));
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return r;
    }

    @Test
    void embedIsRetriedOnTheSameTarget() {
        OpAdapter a = new OpAdapter("a", 2, LlmCapability.EMBEDDINGS);
        Rig r = rig(a);
        LlmEmbeddingResponse res = r.gateway.embed(LlmEmbeddingRequest.single("a", "e1", "hi"));
        assertThat(res).isNotNull();
        assertThat(a.models).containsExactly("a/e1", "a/e1", "a/e1");
        assertThat(r.sleeps).hasSize(2);
    }

    @Test
    void embedFailsOverToTheFallbackChainOfTheModelGroup() {
        OpAdapter a = new OpAdapter("a", 99, LlmCapability.EMBEDDINGS);
        OpAdapter b = new OpAdapter("b", 0, LlmCapability.EMBEDDINGS);
        Rig r = rig(a, b);
        r.props.getRouting().getAliases().put("emb", "a/e1");
        r.gateway.embed(LlmEmbeddingRequest.single(null, "emb", "hi"));
        assertThat(b.models).containsExactly("b/e2");
    }

    @Test
    void fallbackTargetWithoutTheCapabilityIsSkipped() {
        OpAdapter a = new OpAdapter("a", 99, LlmCapability.EMBEDDINGS);
        OpAdapter b = new OpAdapter("b", 0, LlmCapability.MODERATION); // no EMBEDDINGS
        Rig r = rig(a, b);
        r.props.getRouting().getAliases().put("emb", "a/e1");
        assertThatThrownBy(() -> r.gateway.embed(LlmEmbeddingRequest.single(null, "emb", "hi")))
                .isInstanceOf(LlmException.class);
        assertThat(b.models).isEmpty();
    }

    @Test
    void unsupportedCapabilityIsACallerError() {
        Rig r = rig(new OpAdapter("a", 0, LlmCapability.EMBEDDINGS));
        assertThatThrownBy(() -> r.gateway.moderate(LlmModerationRequest.of("a", "x")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void redundantProviderPrefixIsStripped() {
        OpAdapter a = new OpAdapter("a", 0, LlmCapability.EMBEDDINGS);
        Rig r = rig(a);
        r.gateway.embed(LlmEmbeddingRequest.single("a", "a/e1", "hi"));
        assertThat(a.models).containsExactly("a/e1");
    }

    @Test
    void malformedChainEntriesAreReported() {
        Rig r = rig(new OpAdapter("a", 0, LlmCapability.EMBEDDINGS));
        r.props.getRouting().getFallbackChains().put("x", List.of("nope/zzz", "a/ok", " "));
        // "emb" -> b/e2 (b not registered), plus "nope/zzz" and the blank entry
        assertThat(new LlmRouter(r.registry, r.props).validateChains()).hasSize(3);
    }

    @Test
    void embedRetryGoesToAFreeSiblingWithoutWaitOrFallbackDepth() {
        var props = new com.llmate.config.LlmateProperties();
        var models = new ArrayList<String>();
        var made = new java.util.LinkedHashMap<String, OpAdapter>();
        for (String m : List.of("e-a", "e-b")) {
            var e = new com.llmate.config.LlmateProperties.ModelEntry();
            e.setName("emb");
            e.setModel(m);
            e.setBaseUrl("http://x");
            e.setWeight(1.0);
            props.getModelList().add(e);
        }
        var factory = new com.llmate.provider.ProviderClientFactory() {
            @Override public String providerType() { return "openai-compatible"; }
            @Override public LlmProviderAdapter create(Deployment d) {
                return made.computeIfAbsent(d.id(), id -> new OpAdapter(id, id.endsWith("-1") ? 99 : 0,
                        LlmCapability.EMBEDDINGS));
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        var router = new LlmRouter(registry, props, dr);
        var sleeps = new ArrayList<Duration>();
        var gateway = new com.llmate.gateway.LlmGateway(router, registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), RoutingMetrics.none(), sleeps::add, () -> 0.0);
        var res = gateway.embedWithMeta(LlmEmbeddingRequest.single(null, "emb", "hi"));
        assertThat(res.fallbackDepth()).isZero();
        assertThat(res.retries()).isEqualTo(1);
        assertThat(sleeps).isEmpty();
        assertThat(res.servedBy()).endsWith("/e-b");
    }
}
