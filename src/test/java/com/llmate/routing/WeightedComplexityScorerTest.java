package com.llmate.routing;

import static com.llmate.routing.ComplexityRouter.Tier.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.routing.ComplexityRouter.Tier;
import com.llmate.routing.ComplexityRouter.Weighted;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LiteLLM {@code tests/unit/router_strategy/test_complexity_router.py} cases ported to the weighted scorer
 * ({@code classifier_type: heuristic}): the tier of each prompt and the reasoning-override floor.
 */
class WeightedComplexityScorerTest {

    private static final String PROS_AND_CONS =
            "Give me the pros and cons, step by step, of moving our checkout service to an event-driven architecture.";

    /** The boundaries of the LiteLLM test fixture {@code basic_config}. */
    private static final Weighted FIXTURE = new Weighted(Map.of(), Map.of(),
            Map.of("simple-medium", 0.25, "medium-complex", 0.50, "complex-reasoning", 0.75), null);

    private static Tier tier(String prompt) {
        return ComplexityRouter.classifyWeighted(prompt, FIXTURE, Map.of());
    }

    private static double score(String prompt) {
        return ComplexityRouter.weightedScore(prompt, Weighted.DEFAULT).score();
    }

    @Test
    void shortPromptsAndGreetingsAreSimple() {
        assertThat(tier("What is Python?")).isEqualTo(SIMPLE);
        assertThat(tier("Hello, how are you?")).isEqualTo(SIMPLE);
        assertThat(tier("Hi there!")).isEqualTo(SIMPLE);
    }

    @Test
    void definitionQuestionsAreSimple() {
        for (String p : List.of("What is machine learning?", "Define artificial intelligence", "Who is Alan Turing?")) {
            assertThat(tier(p)).as(p).isEqualTo(SIMPLE);
        }
    }

    @Test
    void aLongPromptScoresPositive() {
        String longPrompt = "Explain the following concept in detail: "
                + "distributed systems architecture and microservices patterns ".repeat(50);
        assertThat(score(longPrompt)).isPositive();
    }

    @Test
    void twoReasoningMarkersForceReasoning() {
        assertThat(tier("Let's think step by step. Analyze this carefully and reason through each option. Show your work."))
                .isEqualTo(REASONING);
        assertThat(tier("Think step by step and reason through this: Analyze the pros and cons of different database "
                + "architectures for our distributed system, considering performance, scalability, and consistency tradeoffs"))
                .isEqualTo(REASONING);
    }

    @Test
    void theOverrideDoesNotRescueASimpleScore() {
        assertThat(score("hi, step by step, pros and cons")).isLessThan(0.25);
        assertThat(tier("hi, step by step, pros and cons")).isEqualTo(SIMPLE);
    }

    @Test
    void anExplicitZeroFloorRestoresTheUnconditionalOverride() {
        var w = new Weighted(Map.of(), Map.of(), FIXTURE.boundaries(), 0.0);
        assertThat(ComplexityRouter.classifyWeighted("hi, step by step, pros and cons", w, Map.of())).isEqualTo(REASONING);
    }

    @Test
    void theFloorDefaultsToTheSimpleMediumBoundaryAndFollowsIt() {
        var low = new Weighted(Map.of(), Map.of(), Map.of("simple-medium", 0.20), null);
        var high = new Weighted(Map.of(), Map.of(), Map.of("simple-medium", 0.30), null);
        assertThat(ComplexityRouter.classifyWeighted(PROS_AND_CONS, low, Map.of())).isEqualTo(REASONING);
        assertThat(ComplexityRouter.classifyWeighted(PROS_AND_CONS, high, Map.of())).isNotEqualTo(REASONING);
    }

    @Test
    void theProsAndConsPromptScoresExactlyOnTheSimpleMediumBoundary() {
        // LiteLLM test_reasoning_override_applies_at_the_simple_medium_boundary: score == boundary (0.25), still REASONING
        assertThat(score(PROS_AND_CONS)).isEqualTo(0.25);
        assertThat(tier(PROS_AND_CONS)).isEqualTo(REASONING);
    }

    @Test
    void anExplicitFloorOverridesTheBoundary() {
        var w = new Weighted(Map.of(), Map.of(), Map.of("simple-medium", 0.10), 0.90);
        assertThat(ComplexityRouter.classifyWeighted(PROS_AND_CONS, w, Map.of())).isNotEqualTo(REASONING);
    }

    @Test
    void multiStepAndManyQuestionsAreSeen() {
        assertThat(ComplexityRouter.weightedScore("First analyze the data, then create a visualization, then write a report",
                Weighted.DEFAULT).score()).isGreaterThan(0);
        double many = score("What is the capital? Where is it located? How many people live there? What's the climate like?");
        double few = score("What is the capital? Where is it located?");
        assertThat(many).isGreaterThan(few);
    }

    @Test
    void aSingleWordKeywordNeedsWordBoundaries() {
        // "api" must not match inside "capital"; the code dimension stays at zero
        assertThat(score("the capital of france is paris and it is a lovely place to visit in the summer"))
                .isLessThanOrEqualTo(0.0);
    }

    @Test
    void keywordRulesStillRaiseTheTier() {
        assertThat(ComplexityRouter.classifyWeighted("hello", Weighted.DEFAULT, Map.of("complex", List.of("hello"))))
                .isEqualTo(COMPLEX);
    }

    @Test
    void customBoundariesAndWeightsApply() {
        var w = new Weighted(Map.of(), Map.of("codePresence", 1.0), Map.of("simple-medium", 0.4), null);
        assertThat(ComplexityRouter.classifyWeighted("debug the python function with an exception in the api", w, Map.of()))
                .isNotEqualTo(SIMPLE);
    }

    @Test
    void theScorerPropertySwitchesTheRouter() {
        // the legacy integer scorer rates this COMPLEX (no such tier: falls to simple); the weighted one rates it REASONING
        String prompt = "Let's think step by step. Analyze this carefully and reason through each option. Show your work.";
        for (String scorer : List.of("legacy", "weighted")) {
            var a = new RouterTestSupport.FakeAdapter("openai").thenOk("x");
            var rig = new RouterTestSupport.Rig().configure(p -> {
                p.getRouting().setComplexityEnabled(true);
                p.getRouting().setComplexityScorer(scorer);
                p.getRouting().setComplexityTiers(Map.of("simple", "openai/gpt-4o-mini", "reasoning", "openai/gpt-4o"));
            }).build(a);
            var res = rig.gateway.chat(com.llmate.model.LlmChatRequest.builder().model("auto").userMessage(prompt).build());
            assertThat(res.getServedBy()).isEqualTo(scorer.equals("weighted") ? "openai/gpt-4o" : "openai/gpt-4o-mini");
        }
    }
}
