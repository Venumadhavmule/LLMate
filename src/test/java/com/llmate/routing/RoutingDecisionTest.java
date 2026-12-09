package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoutingDecisionTest {

    @Test
    void logLineContainsAllFacts() {
        RoutingDecision d = new RoutingDecision("chat", "fast", List.of("fast", "openai/gpt-4o"), "openai/gpt-4o",
                List.of("openai/gpt-4o", "anthropic/claude"), "anthropic/claude", 1, 2, null);
        String line = d.toLogLine();
        assertTrue(line.contains("requested='fast'"));
        assertTrue(line.contains("attempted=[openai/gpt-4o, anthropic/claude]"));
        assertTrue(line.contains("served=anthropic/claude"));
        assertTrue(line.contains("fallbackDepth=1 retries=2 error=null"));
    }

    @Test
    void failedCallHasNoServedAndNullListsBecomeEmpty() {
        RoutingDecision d = new RoutingDecision("EMBEDDINGS", "e", null, "p/m", null, null, 0, 0,
                LlmFailureKind.RATE_LIMIT);
        assertEquals(List.of(), d.keys());
        assertTrue(d.toLogLine().contains("served=null"));
        assertTrue(d.toLogLine().contains("error=RATE_LIMIT"));
    }
}
