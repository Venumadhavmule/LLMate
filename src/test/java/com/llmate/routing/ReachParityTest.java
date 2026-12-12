package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Table port of the chain cases of LiteLLM {@code router-core/tests/reach.rs}: which targets a name reaches through
 * the fallback families, each once and breadth first, and how {@code max-fallbacks} cuts a chain. Aliases, teams and
 * wildcard patterns of the Rust table have no LLMate equivalent here and are not ported.
 */
class ReachParityTest {

    static Stream<Arguments> cases() {
        return Stream.of(
                // no chain: nothing is reached
                Arguments.of("no fallbacks", Map.of(), Map.of(), Map.of(), 5, "claude", List.of()),
                // a fallback, then a fallback of that fallback
                Arguments.of("a fallback of a fallback", Map.of("a", List.of("b"), "b", List.of("c")),
                        Map.of(), Map.of(), 5, "a", List.of("b", "c")),
                // the model itself in its own chain is not listed (a cycle)
                Arguments.of("a cycle back to the model", Map.of("a", List.of("a", "b")),
                        Map.of(), Map.of(), 5, "a", List.of("b")),
                // the star chain serves every group that has none of its own
                Arguments.of("the chain of every group", Map.of("*", List.of("backup")),
                        Map.of(), Map.of(), 5, "other", List.of("backup")),
                // max-fallbacks truncates each chain before it is followed
                Arguments.of("max-fallbacks truncates a chain", Map.of("a", List.of("b", "c", "d")),
                        Map.of(), Map.of(), 2, "a", List.of("b", "c")),
                // each family is reached through its own chain
                Arguments.of("a content-policy chain", Map.of(), Map.of(),
                        Map.of("a", List.of("safe")), 5, "a", List.of("safe")),
                Arguments.of("a context-window chain", Map.of(), Map.of("a", List.of("big")),
                        Map.of(), 5, "a", List.of("big"))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void reachFollowsEveryFamilyOnceBreadthFirst(String name, Map<String, List<String>> regular,
            Map<String, List<String>> contextWindow, Map<String, List<String>> contentPolicy, int maxFallbacks,
            String from, List<String> expected) {
        LlmateProperties props = new LlmateProperties();
        regular.forEach((k, v) -> props.getRouting().getFallbackChains().put(k, v));
        props.getRouting().setContextWindowFallbacks(new java.util.HashMap<>(contextWindow));
        props.getRouting().setContentPolicyFallbacks(new java.util.HashMap<>(contentPolicy));
        props.getRouting().setMaxFallbacks(maxFallbacks);
        var hops = new FallbackChains(props).reach(from);
        assertThat(hops.stream().map(h -> (String) h.get("name"))).containsExactlyElementsOf(expected);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("viaCases")
    void eachHopNamesItsFamilyAndDepth(String name, String via, int depth) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getFallbackChains().put("a", List.of("b"));
        props.getRouting().getContentPolicyFallbacks().put("a", List.of("safe"));
        props.getRouting().setContextWindowFallbacks(Map.of("a", List.of("big")));
        var hop = new FallbackChains(props).reach("a").stream()
                .filter(h -> h.get("name").equals(name)).findFirst().orElseThrow();
        assertThat(hop).containsEntry("via", via).containsEntry("depth", depth).containsEntry("from", "a");
    }

    static Stream<Arguments> viaCases() {
        return Stream.of(
                Arguments.of("b", "fallback-chains", 1),
                Arguments.of("safe", "content-policy-fallbacks", 1),
                Arguments.of("big", "context-window-fallbacks", 1));
    }
}
