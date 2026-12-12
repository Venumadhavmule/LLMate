package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** LiteLLM {@code modality_routing}: an image request never lands on a text-only tier model. */
class ComplexityModalityGateTest {

    private static LlmChatRequest imageRequest() {
        return LlmChatRequest.builder().model("auto").messages(List.of(new LlmMessage(MessageRole.USER, "hello",
                null, null, List.of("data:image/png;base64,AAAA")))).build();
    }

    private static LlmRouter router(boolean gate, String dflt, Map<String, String> tiers) {
        return new RouterTestSupport.Rig().configure(p -> {
            p.getRouting().setComplexityEnabled(true);
            p.getRouting().setComplexityModalityRouting(gate);
            p.getRouting().setComplexityDefaultModel(dflt);
            p.getRouting().setComplexityTiers(tiers);
        }).build(new RouterTestSupport.FakeAdapter("openai").thenOk("x")).router;
    }

    private static final Map<String, String> TIERS = Map.of("simple", "openai/gpt-3.5-turbo", "medium", "openai/gpt-4o");

    @Test
    void aTextOnlyTierModelIsKeptWhenTheGateIsOff() {
        assertThat(router(false, null, TIERS).preRoute(imageRequest()).getModel()).isEqualTo("openai/gpt-3.5-turbo");
    }

    @Test
    void anImageMovesUpToTheNearestTierWithVision() {
        var routed = router(true, null, TIERS).preRoute(imageRequest());
        assertThat(routed.getModel()).isEqualTo("openai/gpt-4o");
        assertThat(routed.getComplexityTier()).isEqualTo("medium");
    }

    @Test
    void aTextRequestIsNotTouchedByTheGate() {
        var text = LlmChatRequest.builder().model("auto").userMessage("hello").build();
        assertThat(router(true, null, TIERS).preRoute(text).getModel()).isEqualTo("openai/gpt-3.5-turbo");
    }

    @Test
    void theDefaultModelTakesOverWhenNoHigherTierHasVision() {
        var routed = router(true, "openai/gpt-4o", Map.of("simple", "openai/gpt-3.5-turbo")).preRoute(imageRequest());
        assertThat(routed.getModel()).isEqualTo("openai/gpt-4o");
        assertThat(routed.getComplexityTier()).isNull();
    }

    @Test
    void noCapableModelIsABadRequest() {
        var r = router(true, null, Map.of("simple", "openai/gpt-3.5-turbo"));
        assertThatThrownBy(() -> r.preRoute(imageRequest())).isInstanceOf(LlmException.class)
                .hasMessageContaining("image or audio");
    }

    @Test
    void aVisionTierModelIsKept() {
        var routed = router(true, null, Map.of("simple", "openai/gpt-4o", "medium", "openai/gpt-3.5-turbo")).preRoute(imageRequest());
        assertThat(routed.getModel()).isEqualTo("openai/gpt-4o");
        assertThat(routed.getComplexityTier()).isEqualTo("simple");
    }
}
