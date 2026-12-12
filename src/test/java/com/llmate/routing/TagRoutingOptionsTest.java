package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** tag-routing-prefix, enable-tag-filtering per group and allow-fail-open (LiteLLM tag_based_routing options). */
class TagRoutingOptionsTest {

    private static LlmateProperties.ModelEntry entry(String name, String model, String... tags) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName(name);
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setWeight(1.0);
        e.setTags(Set.of(tags));
        return e;
    }

    private static final class Rig {
        final LlmateProperties props = new LlmateProperties();
        DeploymentRegistry dr;
        LlmRouter router;

        Rig(LlmateProperties.ModelEntry... entries) {
            props.setModelList(new ArrayList<>(List.of(entries)));
            ProviderRegistry registry = new ProviderRegistry(List.of());
            dr = new DeploymentRegistry(props, registry, List.of(new ParityPhaseATest.FakeFactory()), () -> 0.0);
            router = new LlmRouter(registry, props, dr);
        }

        /** Candidate key to status for the group and the given (already routed) tags. */
        Map<String, String> status(String group, Set<String> tags) {
            Map<String, String> out = new java.util.LinkedHashMap<>();
            dr.candidates(group, k -> false, null, tags).forEach(c -> out.put(c.key(), c.status()));
            return out;
        }
    }

    private static LlmChatRequest tagged(String... tags) {
        return LlmChatRequest.builder().model("g").userMessage("hi")
                .providerOptions(Map.of("tags", List.of(tags))).build();
    }

    @Test
    void withAPrefixOnlyPrefixedTagsRouteAndTheyLoseThePrefix() {
        Rig r = new Rig(entry("g", "a", "eu"), entry("g", "b", "us"));
        r.props.getRouting().setTagRoutingPrefix("route:");
        assertThat(r.router.effectiveTags(tagged("route:eu", "plain"))).containsExactly("eu");
        assertThat(r.router.effectiveTags(List.of("plain"))).isEmpty();
        assertThat(r.status("g", r.router.effectiveTags(tagged("route:eu", "plain"))))
                .containsEntry("g-1/a", "eligible").containsEntry("g-2/b", "tag-filtered");
    }

    @Test
    void aPrefixedTagNoDeploymentCarriesIsARealAskAndFallsBackAsBefore() {
        Rig r = new Rig(entry("g", "a", "eu"), entry("g", "b", "us"));
        r.props.getRouting().setTagRoutingPrefix("route:");
        Set<String> tags = r.router.effectiveTags(tagged("route:mars"));
        assertThat(tags).containsExactly("mars");
        assertThat(r.status("g", tags).values()).doesNotContain("tag-filtered");
    }

    @Test
    void withoutAPrefixEveryTagRoutes() {
        Rig r = new Rig(entry("g", "a", "eu"), entry("g", "b", "us"));
        assertThat(r.router.effectiveTags(tagged("eu"))).containsExactly("eu");
    }

    @Test
    void enableTagFilteringFalseIgnoresTheTagsOfThatGroupOnly() {
        LlmateProperties.ModelEntry off = entry("g", "a", "eu");
        off.setEnableTagFiltering(false);
        Rig r = new Rig(off, entry("g", "b", "us"), entry("h", "c", "eu"), entry("h", "d", "us"));
        assertThat(r.status("g", Set.of("us")).values()).doesNotContain("tag-filtered");
        assertThat(r.status("h", Set.of("us")))
                .containsEntry("h-1/c", "tag-filtered").containsEntry("h-2/d", "eligible");
    }

    @Test
    void allowFailOpenSendsAnUnmatchedRequestToTheUntaggedDeployments() {
        LlmateProperties.ModelEntry untagged = entry("g", "b");
        untagged.setAllowFailOpen(true);
        Rig open = new Rig(entry("g", "a", "eu"), untagged);
        assertThat(open.status("g", Set.of("xx")))
                .containsEntry("g-1/a", "tag-filtered").containsEntry("g-2/b", "eligible");

        Rig closed = new Rig(entry("g", "a", "eu"), entry("g", "b"));
        assertThat(closed.status("g", Set.of("xx")).values()).doesNotContain("tag-filtered");
    }

    @Test
    void anUnknownRequiredTagKeepsTheWholeGroupEvenWithFailOpen() {
        LlmateProperties.ModelEntry untagged = entry("g", "b");
        untagged.setAllowFailOpen(true);
        Rig r = new Rig(entry("g", "a", "eu"), untagged);
        assertThat(r.status("g", Set.of("&ghost")).values()).doesNotContain("tag-filtered");
    }
}
