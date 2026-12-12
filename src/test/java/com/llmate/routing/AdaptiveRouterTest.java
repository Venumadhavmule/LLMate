package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.routing.AdaptiveRouter.Candidate;
import com.llmate.store.InMemorySharedStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdaptiveRouterTest {

    private static LlmMessage u(String s) {
        return new LlmMessage(MessageRole.USER, s);
    }

    private static LlmMessage a(String s) {
        return new LlmMessage(MessageRole.ASSISTANT, s);
    }

    private static LlmChatRequest req(String sid, Map<String, Object> opts, LlmMessage... msgs) {
        var o = new java.util.HashMap<String, Object>(opts);
        o.put("session_id", sid);
        return LlmChatRequest.builder().model("adapt").messages(List.of(msgs)).providerOptions(o).build();
    }

    private AdaptiveRouter router(double qw, double cw, InMemorySharedStore store) {
        return new AdaptiveRouter("adapt", "fallback", qw, cw,
                List.of(new Candidate("small", 1, List.of(), 1.0), new Candidate("big", 3, List.of(RequestType.WRITING), 1.0)),
                store, new Random(1), () -> 0L);
    }

    @Test
    void theHigherTierWinsOnEqualCostAndMinQualityTierFilters() {
        AdaptiveRouter r = router(0.7, 0.3, null);
        int big = 0;
        for (int i = 0; i < 50; i++) {
            if (r.route(req("s" + i, Map.of(), u("draft an email to the team"))).equals("big")) big++;
        }
        assertThat(big).isGreaterThan(45); // prior mean 0.95 (tier 3 + strength) against 0.3
        assertThat(r.route(req("x", Map.of("min_quality_tier", 3), u("hello")))).isEqualTo("big");
        assertThat(r.route(req("y", Map.of("min_quality_tier", "9"), u("hello")))).isEqualTo("fallback");
        assertThat(r.route(req("z", Map.of("min_quality_tier", "junk"), u("hello")))).isIn("small", "big");
    }

    @Test
    void aSignalOnTheNextTurnTrainsTheModelThatAnsweredAndNoUserMessageGivesTheDefault() {
        InMemorySharedStore store = new InMemorySharedStore();
        AdaptiveRouter r = router(0.7, 0.3, store);
        String first = r.route(req("s", Map.of(), u("write a python script to parse logs")));
        var before = r.cellOf(first, RequestType.CODE_GENERATION);
        // the user gives up after the answer: +1 beta for the model that served turn 1 (the cell of the first turn's type)
        r.route(req("s", Map.of(), u("write a python script to parse logs"), a("here you go"), u("forget it")));
        var after = r.cellOf(first, RequestType.CODE_GENERATION);
        assertThat(after.beta()).isEqualTo(before.beta() + 1);
        assertThat(after.alpha()).isEqualTo(before.alpha());
        // first turn: nothing was credited
        assertThat(r.route(LlmChatRequest.builder().model("adapt").messages(List.of(new LlmMessage(MessageRole.SYSTEM, "s"))).build()))
                .isEqualTo("fallback");
    }

    @Test
    void wiredThroughLlmRouterAndABadConfigIsAStartupError() {
        LlmateProperties props = new LlmateProperties();
        var small = entry("small", 1);
        var big = entry("big", 3);
        big.setAdaptiveStrengths(List.of("writing"));
        props.setModelList(new ArrayList<>(List.of(small, big)));
        var cfg = new LlmateProperties.RoutingConfig.AdaptiveRouterConfig();
        cfg.setAvailableModels(List.of("small", "big"));
        props.getRouting().getAdaptiveRouters().put("adapt", cfg);
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        LlmRouter lr = new LlmRouter(new ProviderRegistry(List.of()), props, dr);
        assertThat(lr.preRoute(req("s", Map.of("min_quality_tier", 3), u("hi"))).getModel()).isEqualTo("big");
        assertThat(lr.preRoute(LlmChatRequest.builder().model("small").messages(List.of(u("hi"))).build()).getModel()).isEqualTo("small");
        assertThatThrownBy(() -> lr.preRoute(req("t", Map.of("min_quality_tier", 9), u("hi"))))
                .hasMessageContaining("no default-model");

        cfg.setAvailableModels(List.of("small", "ghost"));
        props.getRouting().getAdaptiveRouters().put("other", cfg);
        assertThatThrownBy(lr::validateAtStartup).hasMessageContaining("ghost");
        big.setQualityTier(4);
        cfg.setAvailableModels(List.of("small", "big"));
        props.getRouting().getAdaptiveRouters().remove("other");
        var lr2 = new LlmRouter(new ProviderRegistry(List.of()), props, dr);
        assertThatThrownBy(lr2::validateAtStartup).hasMessageContaining("must be 1, 2 or 3");
    }

    private static LlmateProperties.ModelEntry entry(String group, int tier) {
        var e = new LlmateProperties.ModelEntry();
        e.setName(group);
        e.setModel("m-" + group);
        e.setBaseUrl("http://x");
        e.setQualityTier(tier);
        return e;
    }
}
