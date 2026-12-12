package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmCapability;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmUsage;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.routing.AutoRouter.Route;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** LiteLLM {@code auto_router}: semantic routing by utterance similarity, default model, failure falls back. */
class AutoRouterTest {

    /** Fixed vectors by text: "code ..." points along x, "poem ..." along y, anything else is the diagonal. */
    private static float[] vec(String t) {
        String s = t.toLowerCase();
        return s.contains("code") ? new float[] {1, 0} : s.contains("poem") ? new float[] {0, 1} : new float[] {1, 1};
    }

    private static final AutoRouter.Embedder FIXED = (m, texts) -> texts.stream().map(AutoRouterTest::vec).toList();

    private static final List<Route> ROUTES = List.of(
            new Route("coder", List.of("write code", "debug my code"), 0.5),
            new Route("poet", List.of("write a poem", "a poem about spring"), 0.5));

    private static AutoRouter router(AutoRouter.Embedder e) {
        return new AutoRouter("smart", "emb", "dflt", 2000, ROUTES, e);
    }

    @Test
    void theBestRouteAboveItsThresholdNamesTheModel() {
        var d = router(FIXED).route("please fix this code");
        assertThat(d.model()).isEqualTo("coder");
        assertThat(d.route()).isEqualTo("coder");
        assertThat(d.score()).isEqualTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(router(FIXED).route("a poem for you").model()).isEqualTo("poet");
    }

    @Test
    void belowEveryThresholdTheDefaultModelServes() {
        // the diagonal scores 0.707 against both axes; with thresholds at 0.9 nothing matches
        var strict = new AutoRouter("smart", "emb", "dflt", 2000,
                List.of(new Route("coder", List.of("code"), 0.9), new Route("poet", List.of("poem"), 0.9)), FIXED);
        var d = strict.route("hello there");
        assertThat(d.model()).isEqualTo("dflt");
        assertThat(d.route()).isNull();
    }

    @Test
    void theThresholdEdgeIsExclusive() {
        var edge = new AutoRouter("smart", "emb", "dflt", 2000, List.of(new Route("coder", List.of("code"), 1.0)), FIXED);
        assertThat(edge.route("code").model()).isEqualTo("dflt"); // score 1.0 is not above 1.0
    }

    @Test
    void aMissingThresholdIsPointThree() {
        var r = new AutoRouter("smart", "emb", "dflt", 2000, List.of(new Route("coder", List.of("code"), null)), FIXED);
        assertThat(r.route("code").model()).isEqualTo("coder");
        assertThat(r.route("poem").model()).isEqualTo("dflt"); // orthogonal: 0.0
    }

    @Test
    void theRouteWithTheHighestSumOfTopScoresWins() {
        // three weak "poet" utterances beat one perfect "coder" utterance: 3 x 0.707 > 1.0 (semantic-router sums the top 5)
        var r = new AutoRouter("smart", "emb", "dflt", 2000, List.of(
                new Route("coder", List.of("code"), 0.5),
                new Route("poet", List.of("x1", "x2", "x3"), 0.5)), FIXED);
        // query on the x axis: coder scores 1.0, each poet utterance (diagonal) 0.707
        assertThat(r.route("code please").model()).isEqualTo("poet");
    }

    @Test
    void anEmbeddingFailureFallsBackToTheDefaultModel() {
        var d = router((m, t) -> { throw new IllegalStateException("down"); }).route("code");
        assertThat(d.model()).isEqualTo("dflt");
        assertThat(d.failed()).isTrue();
    }

    @Test
    void theIndexIsBuiltOnceAndAFailedBuildIsRetried() {
        var calls = new AtomicInteger();
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        var r = router((m, texts) -> {
            calls.incrementAndGet();
            if (fail.get()) {
                throw new IllegalStateException("down");
            }
            return texts.stream().map(AutoRouterTest::vec).toList();
        });
        assertThat(r.route("code").failed()).isTrue();
        fail.set(false);
        assertThat(r.route("code").model()).isEqualTo("coder");
        int afterFirstSuccess = calls.get();
        r.route("code");
        assertThat(calls.get()).isEqualTo(afterFirstSuccess + 1); // one query embedding, the index is not rebuilt
    }

    @Test
    void longTextIsCutToMaxInputChars() {
        var seen = new ArrayList<Integer>();
        var r = new AutoRouter("smart", "emb", "dflt", 10, List.of(new Route("coder", List.of("code"), 0.5)), (m, texts) -> {
            texts.forEach(t -> seen.add(t.length()));
            return texts.stream().map(AutoRouterTest::vec).toList();
        });
        r.route("code " + "x".repeat(500));
        assertThat(seen).allMatch(n -> n <= 10);
    }

    /** A provider with chat and embeddings: the gateway embeds through it like any embedding call. */
    private static final class EmbChat implements LlmProviderAdapter {
        final List<LlmChatRequest> chats = new ArrayList<>();

        @Override public String providerId() { return "emb"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.CHAT, LlmCapability.EMBEDDINGS); }
        @Override public boolean isAvailable() { return true; }
        @Override public LlmChatResponse chat(LlmChatRequest request) {
            chats.add(request);
            return RouterTestSupport.ok("emb", "ok");
        }
        @Override public LlmEmbeddingResponse embed(LlmEmbeddingRequest r) {
            return new LlmEmbeddingResponse("emb", r.getModel(), r.getInputs().stream().map(AutoRouterTest::vec).toList(),
                    LlmUsage.of(r.getInputs().size(), 0));
        }
    }

    @Test
    void theGatewayRoutesAChatThroughTheAutoRouter() {
        var adapter = new EmbChat();
        var routes = new ArrayList<String[]>();
        var rig = new RouterTestSupport.Rig().configure(p -> {
            var c = new com.llmate.config.LlmateProperties.RoutingConfig.AutoRouterConfig();
            c.setEmbeddingModel("emb/e1");
            c.setDefaultModel("emb/dflt");
            var coder = new com.llmate.config.LlmateProperties.RoutingConfig.AutoRoute();
            coder.setTarget("emb/coder");
            coder.setUtterances(List.of("write code"));
            coder.setThreshold(0.9);
            var poet = new com.llmate.config.LlmateProperties.RoutingConfig.AutoRoute();
            poet.setTarget("emb/poet");
            poet.setUtterances(List.of("write a poem"));
            poet.setThreshold(0.9);
            c.setRoutes(List.of(coder, poet));
            p.getRouting().setAutoRouters(Map.of("smart", c));
        }).build();
        rig.registry = new com.llmate.provider.ProviderRegistry(List.of(adapter));
        rig.router = new LlmRouter(rig.registry, rig.props);
        rig.gateway = new com.llmate.gateway.LlmGateway(rig.router, rig.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                rig.props, new RetryPolicy(rig.props), RoutingMetrics.none(), rig.sleeps::add, () -> 0.0);
        assertThat(rig.gateway.chat(LlmChatRequest.builder().model("smart").userMessage("fix my code").build()).getServedBy())
                .isEqualTo("emb/coder");
        assertThat(rig.gateway.chat(LlmChatRequest.builder().model("smart").userMessage("a poem please").build()).getServedBy())
                .isEqualTo("emb/poet");
        assertThat(rig.gateway.chat(LlmChatRequest.builder().model("smart").userMessage("what time is it").build()).getServedBy())
                .isEqualTo("emb/dflt");
    }
}
