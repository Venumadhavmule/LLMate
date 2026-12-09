package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.routing.AdaptiveSignals.Delta;
import com.llmate.routing.AdaptiveSignals.Session;
import com.llmate.routing.AdaptiveSignals.Turn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveSignalsTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Write a Python script to parse logs|CODE_GENERATION",
            "implement a rate limiter class|CODE_GENERATION",
            "Explain this code to me|CODE_UNDERSTANDING",
            "why is my app throwing this exception|CODE_UNDERSTANDING",
            "Review my code please|CODE_UNDERSTANDING",
            "Design a system for payments|TECHNICAL_DESIGN",
            "should I use Postgres or Kafka|TECHNICAL_DESIGN",
            "Solve the equation x^2 = 4|ANALYTICAL_REASONING",
            "what is the probability of two sixes|ANALYTICAL_REASONING",
            "Draft an email to my boss|WRITING",
            "help me more concise|WRITING",
            "Who is the president of France?|FACTUAL_LOOKUP",
            "define entropy|FACTUAL_LOOKUP",
            "tell me a joke|GENERAL",
            "   |GENERAL"})
    void classifier(String text, RequestType expected) {
        assertThat(AdaptiveSignals.classify(text)).isEqualTo(expected);
    }

    @Test
    void nullAndLongTextAreHandled() {
        assertThat(AdaptiveSignals.classify(null)).isEqualTo(RequestType.GENERAL);
        // a match after the 2 000th character is not seen
        assertThat(AdaptiveSignals.classify("x ".repeat(1100) + "write a python script")).isEqualTo(RequestType.GENERAL);
    }

    private static Turn user(String s) {
        return new Turn(s, null, null, null, null);
    }

    @Test
    void misalignmentIsARephrasingAndStagnationANearDuplicate() {
        Session s = new Session("m", RequestType.GENERAL);
        s.apply(new Turn("how do I sort a list in python quickly", "Use sorted(xs) to sort the list", null, null, null));
        Delta d = s.apply(new Turn("python list ordering help needed urgently please", "Use sorted(xs) to sort the list now", null, null, null));
        assertThat(d.misalignment()).isEqualTo(1);
        assertThat(d.stagnation()).isEqualTo(1);
        assertThat(d.deltaBeta()).isEqualTo(2.0);
        // identical user text (jaccard 1) and unrelated text (0) are not misalignment
        assertThat(AdaptiveSignals.misalignment("same words here", "same words here")).isFalse();
        assertThat(AdaptiveSignals.misalignment("alpha beta", "gamma delta")).isFalse();
    }

    @Test
    void satisfactionNeedsThreeTurnsAndFiresOnce() {
        Session s = new Session("m", RequestType.GENERAL);
        assertThat(s.apply(user("thanks")).satisfaction()).isZero();
        assertThat(s.apply(user("thanks a lot")).satisfaction()).isZero();
        Delta d = s.apply(user("perfect, thank you"));
        assertThat(d.satisfaction()).isEqualTo(1);
        assertThat(d.deltaAlpha()).isEqualTo(1.0);
        assertThat(s.apply(user("great")).satisfaction()).isZero();
    }

    @Test
    void disengagementFailureLoopAndExhaustion() {
        assertThat(AdaptiveSignals.disengagement("ok forget it")).isTrue();
        assertThat(AdaptiveSignals.disengagement("keep going")).isFalse();
        assertThat(AdaptiveSignals.failure(List.of(Map.of("is_error", true)))).isTrue();
        assertThat(AdaptiveSignals.failure(List.of(Map.of("content", "")))).isFalse();

        Session s = new Session("m", RequestType.GENERAL);
        Map<String, Object> call = Map.of("name", "grep", "arguments", Map.of("b", 2, "a", 1));
        assertThat(AdaptiveSignals.signature(call)).isEqualTo("grep(a=1,b=2)");
        assertThat(AdaptiveSignals.signature(Map.of("function", Map.of("name", "ls", "arguments", "{}")))).isEqualTo("ls({})");
        Turn t = new Turn(null, null, List.of(call), null, null);
        assertThat(s.apply(t).loop()).isZero();
        assertThat(s.apply(t).loop()).isZero();
        Delta third = s.apply(t);
        assertThat(third.loop()).isEqualTo(1);
        assertThat(third.deltaBeta()).isEqualTo(0.5);

        assertThat(AdaptiveSignals.exhaustion(429, List.of())).isTrue();
        assertThat(AdaptiveSignals.exhaustion(200, List.of(Map.of("content", "Rate limit hit")))).isTrue();
        assertThat(AdaptiveSignals.exhaustion(200, List.of())).isFalse();
        // exhaustion fires but moves neither alpha nor beta
        Delta ex = new Session("m", RequestType.GENERAL).apply(new Turn(null, null, null, null, 503));
        assertThat(ex.anyFired()).isTrue();
        assertThat(ex.deltaAlpha() + ex.deltaBeta()).isZero();
    }
}
