package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * LiteLLM {@code classifier_type} {@code heuristic_first} and {@code hybrid}: the local weighted score decides, and
 * the LLM classifier is asked only when the verdict is not decided.
 */
class ComplexityClassifierModesTest {

    private static final String HELLO = "Hello, how are you?";           // simple, a dimension fires
    private static final String NO_SIGNAL = "The weather is nice in the garden today and the birds are singing along";
    private static final String HARD = "Let's think step by step. Analyze this carefully and reason through each option. Show your work.";

    private record Run(String model, int asked) { }

    private static Run run(String mode, Map<String, String> extra, String prompt, String classifierAnswer) {
        var rig = new RouterTestSupport.Rig().configure(p -> {
            var r = p.getRouting();
            r.setComplexityEnabled(true);
            r.setComplexityClassifier(mode);
            r.setComplexityTiers(Map.of("simple", "openai/small", "medium", "openai/mid", "complex", "openai/big",
                    "reasoning", "openai/huge"));
            if (extra.containsKey("max")) {
                r.setComplexityHeuristicFirstMaxTier(extra.get("max"));
            }
            if (extra.containsKey("margin")) {
                r.setComplexityHybridBoundaryMargin(Double.valueOf(extra.get("margin")));
            }
        }).build(new RouterTestSupport.FakeAdapter("openai").thenOk("x"));
        var asked = new AtomicInteger();
        rig.router.setComplexityClassifier(p -> {
            asked.incrementAndGet();
            return classifierAnswer;
        });
        var routed = rig.router.preRoute(LlmChatRequest.builder().model("auto").userMessage(prompt).build());
        return new Run(routed.getModel(), asked.get());
    }

    @Test
    void heuristicFirstKeepsACheapDecidedTierWithoutAskingTheClassifier() {
        var r = run("heuristic-first", Map.of("max", "simple"), HELLO, "reasoning");
        assertThat(r.model()).isEqualTo("openai/small");
        assertThat(r.asked()).isZero();
    }

    @Test
    void heuristicFirstAsksWhenTheTierIsAboveTheCeiling() {
        var r = run("heuristic-first", Map.of("max", "simple"), HARD, "medium");
        assertThat(r.asked()).isEqualTo(1);
        assertThat(r.model()).isEqualTo("openai/mid");
    }

    @Test
    void heuristicFirstAsksWhenNoDimensionFiredOrNoCeilingIsSet() {
        assertThat(run("heuristic-first", Map.of("max", "simple"), NO_SIGNAL, "complex").asked()).isEqualTo(1);
        assertThat(run("heuristic-first", Map.of(), HELLO, "complex").asked()).isEqualTo(1);
    }

    @Test
    void hybridKeepsAConfidentTierAtAnyLevel() {
        var r = run("hybrid", Map.of("margin", "0.05"), HARD, "simple"); // reasoning override, score far from a boundary
        assertThat(r.asked()).isZero();
        assertThat(r.model()).isEqualTo("openai/huge");
    }

    @Test
    void hybridAsksNearABoundary() {
        // the pros-and-cons prompt scores 0.25: within 0.12 of the 0.15 boundary
        var r = run("hybrid", Map.of("margin", "0.12"),
                "Give me the pros and cons, step by step, of moving our checkout service to an event-driven architecture.",
                "simple");
        assertThat(r.asked()).isEqualTo(1);
        assertThat(r.model()).isEqualTo("openai/small");
    }

    @Test
    void hybridWithoutAMarginAlwaysAsks() {
        assertThat(run("hybrid", Map.of(), HARD, "medium").asked()).isEqualTo(1);
    }

    @Test
    void aClassifierFailureKeepsTheLocalTier() {
        var rig = new RouterTestSupport.Rig().configure(p -> {
            p.getRouting().setComplexityEnabled(true);
            p.getRouting().setComplexityClassifier("hybrid");
            p.getRouting().setComplexityTiers(Map.of("simple", "openai/small", "reasoning", "openai/huge"));
        }).build(new RouterTestSupport.FakeAdapter("openai").thenOk("x"));
        rig.router.setComplexityClassifier(p -> { throw new IllegalStateException("down"); });
        assertThat(rig.router.preRoute(LlmChatRequest.builder().model("auto").userMessage(HARD).build()).getModel())
                .isEqualTo("openai/huge");
    }
}
