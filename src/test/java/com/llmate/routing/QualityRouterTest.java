package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Quality router: keyword short-circuit, quality-tier walk (up, then down), tie-breaks, and the model-list wiring. */
class QualityRouterTest {

    private static final Map<String, Integer> TABLE = Map.of("simple", 1, "medium", 2, "complex", 3, "reasoning", 4);

    private static QualityRouter.Candidate c(String m, int tier, List<String> kw, Integer order, Double cost) {
        return new QualityRouter.Candidate(m, tier, kw, order, cost);
    }

    @Test
    void exactTierThenNearestHigherThenNearestLower() {
        var q = new QualityRouter("q", "dflt", TABLE, List.of(c("t1", 1, List.of(), null, 1.0), c("t3", 3, List.of(), null, 1.0)));
        assertThat(q.modelForTier(1)).isEqualTo("t1");
        assertThat(q.modelForTier(2)).isEqualTo("t3");   // round up first
        assertThat(q.modelForTier(4)).isEqualTo("t3");   // nothing above: round down
        assertThat(new QualityRouter("q", "dflt", TABLE, List.of()).modelForTier(2)).isEqualTo("dflt");
        assertThat(new QualityRouter("q", null, TABLE, List.of()).modelForTier(2)).isNull();
    }

    @Test
    void sameTierIsOrderedByOrderThenCostThenName() {
        var q = new QualityRouter("q", null, TABLE, List.of(
                c("z-cheap", 2, List.of(), null, 0.1), c("a-pricey", 2, List.of(), null, 5.0),
                c("b-ordered", 2, List.of(), 1, 9.0), c("unpriced", 2, List.of(), null, null)));
        assertThat(q.modelForTier(2)).isEqualTo("b-ordered");
        var q2 = new QualityRouter("q", null, TABLE, List.of(
                c("z-cheap", 2, List.of(), null, 0.1), c("a-pricey", 2, List.of(), null, 5.0), c("unpriced", 2, List.of(), null, null)));
        assertThat(q2.modelForTier(2)).isEqualTo("z-cheap");
        var q3 = new QualityRouter("q", null, TABLE, List.of(c("b", 2, List.of(), null, 1.0), c("a", 2, List.of(), null, 1.0)));
        assertThat(q3.modelForTier(2)).isEqualTo("a");
    }

    @Test
    void keywordMatchIsCaseInsensitiveAndTheHighestTierWins() {
        var q = new QualityRouter("q", null, TABLE, List.of(
                c("code-small", 1, List.of("Python"), null, 0.1), c("code-big", 3, List.of("python", "rust"), null, 9.0),
                c("other", 2, List.of("legal"), null, 1.0)));
        var hit = q.keywordOverride("Write me some PYTHON");
        assertThat(hit).contains(new QualityRouter.KeywordMatch("code-big", "python"));
        assertThat(q.keywordOverride("a legal question")).contains(new QualityRouter.KeywordMatch("other", "legal"));
        assertThat(q.keywordOverride("hello")).isEmpty();
    }

    @Test
    void keywordTieInOneTierGoesToOrderThenCost() {
        var q = new QualityRouter("q", null, TABLE, List.of(
                c("pricey", 2, List.of("sql"), null, 5.0), c("cheap", 2, List.of("sql"), null, 1.0), c("first", 2, List.of("sql"), 1, 9.0)));
        assertThat(q.keywordOverride("sql").orElseThrow().model()).isEqualTo("first");
    }

    // -- wired through LlmRouter.preRoute -------------------------------------------------------

    private static LlmateProperties.ModelEntry entry(String group, int tier, List<String> kw, Double cost) {
        var e = new LlmateProperties.ModelEntry();
        e.setName(group);
        e.setModel("m-" + group);
        e.setBaseUrl("http://x");
        e.setQualityTier(tier);
        e.setRoutingKeywords(kw);
        e.setInputCostPerMillion(cost);
        return e;
    }

    private static LlmRouter router(List<String> available, String dflt) {
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(entry("small", 1, List.of(), 0.1), entry("mid", 2, List.of("sql"), 1.0),
                entry("big", 4, List.of(), 10.0))));
        var cfg = new LlmateProperties.RoutingConfig.QualityRouterConfig();
        cfg.setAvailableModels(available);
        cfg.setDefaultModel(dflt);
        props.getRouting().getQualityRouters().put("auto-quality", cfg);
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    private static LlmChatRequest req(String model, String text) {
        return LlmChatRequest.builder().model(model).messages(List.of(new LlmMessage(MessageRole.USER, text))).build();
    }

    @Test
    void aShortQuestionGoesToTheLowestTierAndAKeywordWins() {
        var r = router(List.of("small", "mid", "big"), null);
        assertThat(r.preRoute(req("auto-quality", "What is 2+2?")).getModel()).isEqualTo("small");
        assertThat(r.preRoute(req("auto-quality", "What is 2+2 in SQL?")).getModel()).isEqualTo("mid");
        // another model name is not touched
        assertThat(r.preRoute(req("small", "hi")).getModel()).isEqualTo("small");
    }

    @Test
    void aMissingQualityTierIsAStartupError() {
        var r = router(List.of("small", "ghost"), null);
        assertThatThrownBy(r::validateAtStartup).hasMessageContaining("ghost");
    }

    @Test
    void noUserMessageUsesTheDefaultModelOrFails() {
        var withDefault = router(List.of("small"), "mid");
        var noUser = LlmChatRequest.builder().model("auto-quality").messages(List.of(new LlmMessage(MessageRole.SYSTEM, "s"))).build();
        assertThat(withDefault.preRoute(noUser).getModel()).isEqualTo("mid");
        assertThatThrownBy(() -> router(List.of("small"), null).preRoute(noUser)).hasMessageContaining("no user message");
    }
}
