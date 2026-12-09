package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import com.llmate.model.MessageRole;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** LiteLLM {@code stall_detector.py} (stall escalation) and the complexity router's {@code session_affinity} pin. */
class ComplexityStallAndPinTest {

    private static LlmMessage call(String name, String args) {
        return new LlmMessage(MessageRole.ASSISTANT, null, List.of(new LlmToolCall("c", name, args)), null, null);
    }

    private static List<LlmMessage> turns(String... argsOfSameTool) {
        List<LlmMessage> m = new ArrayList<>();
        m.add(LlmMessage.user("fix the build"));
        for (String a : argsOfSameTool) {
            m.add(call("run", a));
            m.add(new LlmMessage(MessageRole.TOOL, "failed", null, "c", null));
        }
        return m;
    }

    @Test
    void theNewestCallRepeatedAtTheThresholdIsAStall() {
        assertThat(ComplexityRouter.stalled(turns("{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}"), 6, 3)).isTrue();
    }

    @Test
    void argumentOrderDoesNotMatter() {
        assertThat(ComplexityRouter.stalled(turns("{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}", "{\"a\":1,\"b\":2}"), 6, 3)).isTrue();
    }

    @Test
    void differentCallsOrTooFewCallsAreNotAStall() {
        assertThat(ComplexityRouter.stalled(turns("{\"cmd\":\"a\"}", "{\"cmd\":\"b\"}", "{\"cmd\":\"c\"}"), 6, 3)).isFalse();
        assertThat(ComplexityRouter.stalled(turns("{\"cmd\":\"a\"}", "{\"cmd\":\"a\"}"), 6, 3)).isFalse();
    }

    @Test
    void aTaskThatMovedOnIsNotStalled() {
        // three old repeats, then a different newest call: anchored on the newest call
        var m = turns("{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}", "{\"cmd\":\"test\"}");
        assertThat(ComplexityRouter.stalled(m, 6, 3)).isFalse();
    }

    @Test
    void aRetryLoopBrokenByAnUnrelatedLookupStillCounts() {
        var m = new ArrayList<>(turns("{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}"));
        m.add(call("read", "{\"f\":1}"));
        m.add(call("run", "{\"cmd\":\"make\"}"));
        assertThat(ComplexityRouter.stalled(m, 6, 3)).isTrue();
    }

    @Test
    void callsOlderThanTheWindowAreIgnored() {
        var m = turns("{\"cmd\":\"make\"}", "{\"cmd\":\"x1\"}", "{\"cmd\":\"x2\"}", "{\"cmd\":\"x3\"}", "{\"cmd\":\"make\"}");
        assertThat(ComplexityRouter.stalled(m, 3, 2)).isFalse();
    }

    @Test
    void escalateGoesToTheNextConfiguredTierAndNeverPastTheTop() {
        var tiers = Map.of("simple", "a", "complex", "b");
        assertThat(ComplexityRouter.escalate(ComplexityRouter.Tier.SIMPLE, tiers)).isEqualTo(ComplexityRouter.Tier.COMPLEX);
        assertThat(ComplexityRouter.escalate(ComplexityRouter.Tier.COMPLEX, tiers)).isEqualTo(ComplexityRouter.Tier.COMPLEX);
    }

    private static LlmRouter router(java.util.function.Consumer<com.llmate.config.LlmateProperties.RoutingConfig> c) {
        return new RouterTestSupport.Rig().configure(p -> {
            p.getRouting().setComplexityEnabled(true);
            p.getRouting().setComplexityTiers(Map.of("simple", "openai/small", "medium", "openai/mid", "reasoning", "openai/huge"));
            c.accept(p.getRouting());
        }).build(new RouterTestSupport.FakeAdapter("openai").thenOk("x")).router;
    }

    @Test
    void aStalledRequestMovesOneTierUp() {
        var r = router(c -> c.setComplexityStallEscalation(true));
        var stalled = LlmChatRequest.builder().model("auto").messages(
                turns("{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}")).build();
        assertThat(r.preRoute(stalled).getModel()).isEqualTo("openai/mid"); // "fix the build" is simple, +1 tier
        var plain = LlmChatRequest.builder().model("auto").userMessage("hello").build();
        assertThat(r.preRoute(plain).getModel()).isEqualTo("openai/small");
    }

    @Test
    void stallEscalationIsOffByDefault() {
        var r = router(c -> { });
        var stalled = LlmChatRequest.builder().model("auto").messages(
                turns("{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}", "{\"cmd\":\"make\"}")).build();
        assertThat(r.preRoute(stalled).getModel()).isEqualTo("openai/small");
    }

    @Test
    void aSessionKeepsTheTierOfItsFirstTurn() {
        var r = router(c -> c.setComplexitySessionAffinity(true));
        var first = LlmChatRequest.builder().model("auto").userMessage("hello")
                .providerOptions(Map.of("session_id", "s1")).build();
        assertThat(r.preRoute(first).getModel()).isEqualTo("openai/small");
        var hard = LlmChatRequest.builder().model("auto")
                .userMessage("Let's think step by step. Analyze this carefully and reason through each option. Show your work.")
                .providerOptions(Map.of("session_id", "s1")).build();
        assertThat(r.preRoute(hard).getModel()).isEqualTo("openai/small"); // pinned: not re-classified
        var otherSession = LlmChatRequest.builder().model("auto").userMessage(hard.getMessages().get(0).getContent())
                .providerOptions(Map.of("session_id", "s2")).build();
        assertThat(r.preRoute(otherSession).getModel()).isNotEqualTo("openai/small");
    }

    @Test
    void aRequestWithoutASessionIsClassifiedEachTime() {
        var r = router(c -> c.setComplexitySessionAffinity(true));
        assertThat(r.preRoute(LlmChatRequest.builder().model("auto").userMessage("hello").build()).getModel())
                .isEqualTo("openai/small");
    }

    @Test
    void thePinExpiresAfterTheIdleTtlAndIsRefreshedOnUse() {
        var now = new AtomicLong(0);
        var pins = new ComplexityPins(now::get);
        var ttl = Duration.ofSeconds(100);
        pins.put("s", ComplexityRouter.Tier.MEDIUM, ttl);
        now.set(90_000);
        assertThat(pins.get("s", ttl)).isEqualTo(ComplexityRouter.Tier.MEDIUM); // refreshed to 190 s
        now.set(180_000);
        assertThat(pins.get("s", ttl)).isEqualTo(ComplexityRouter.Tier.MEDIUM); // refreshed to 280 s
        now.set(400_000);
        assertThat(pins.get("s", ttl)).isNull();
    }
}
