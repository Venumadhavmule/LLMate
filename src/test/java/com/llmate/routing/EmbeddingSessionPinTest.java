package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.provider.ProviderRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Session pins for embeddings: a {@code sessionId} on the request pins the session like chat's {@code session_id}. */
class EmbeddingSessionPinTest {

    private final EmbeddingBatchSplitTest.Factory factory = new EmbeddingBatchSplitTest.Factory();
    private com.llmate.gateway.LlmGateway gw;
    private DeploymentRegistry dr;

    private void setup(boolean affinity) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityEnabled(affinity);
        for (int i = 0; i < 2; i++) {
            var e = new LlmateProperties.ModelEntry();
            e.setName("emb");
            e.setModel("m");
            e.setApiKey("k");
            e.setBaseUrl("http://x");
            props.getModelList().add(e);
        }
        ProviderRegistry registry = new ProviderRegistry(List.of());
        dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        gw = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
    }

    private static LlmEmbeddingRequest req(String session) {
        return new LlmEmbeddingRequest(null, "emb", List.of("x"), null, session);
    }

    @Test
    void aPinnedSessionGoesBackToItsDeployment() {
        setup(true);
        dr.pin("emb", "s1", dr.byId("emb-2").orElseThrow());
        assertThat(gw.embedWithMeta(req("s1")).servedBy()).isEqualTo("emb-2/m");
        // no session, or another one: the plain pick (random 0.0 takes the first deployment)
        assertThat(gw.embedWithMeta(req(null)).servedBy()).isEqualTo("emb-1/m");
        assertThat(gw.embedWithMeta(req("s2")).servedBy()).isEqualTo("emb-1/m");
    }

    @Test
    void theServingDeploymentIsPinnedAfterTheCall() {
        setup(true);
        gw.embedWithMeta(req("s3"));
        assertThat(dr.pinned("emb", "s3", k -> false, java.util.Set.of()).orElseThrow().describe()).isEqualTo("emb-1/m");
    }

    @Test
    void withoutAffinityTheSessionIsIgnored() {
        setup(false);
        dr.pin("emb", "s1", dr.byId("emb-2").orElseThrow());
        assertThat(gw.embedWithMeta(req("s1")).servedBy()).isEqualTo("emb-1/m");
    }
}
