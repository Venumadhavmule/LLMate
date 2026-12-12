package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PromptCacheAffinityTest {

    private static LlmateProperties.ModelEntry entry(String model) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("claude");
        e.setModel(model);
        e.setBaseUrl("http://x");
        return e;
    }

    private static LlmChatRequest req(String system, String question) {
        return LlmChatRequest.builder().model("claude")
                .messages(List.of(new LlmMessage(MessageRole.SYSTEM, system), new LlmMessage(MessageRole.USER, question)))
                .build();
    }

    private LlmRouter router(boolean on, double random) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setPromptCacheAffinity(on);
        props.getRouting().setPromptCacheMinChars(100);
        props.setModelList(new ArrayList<>(List.of(entry("m-a"), entry("m-b"))));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> random);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    @Test
    void longPrefixGoesBackToTheDeploymentThatServedIt() {
        LlmRouter r = router(true, 0.1); // a plain pick would always take claude-1 (m-a)
        String system = "You are a careful assistant. ".repeat(10);
        LlmChatRequest first = req(system, "q1");
        ProviderResolution b = r.deployments().byId("claude-2").orElseThrow();
        r.rePin(first, b); // claude-2 served it (e.g. failover)
        assertThat(r.resolve(req(system, "another question")).describe()).isEqualTo("claude-2/m-b");
        // a different prefix is not pinned
        assertThat(r.resolve(req("Other system prompt. ".repeat(10), "q")).describe()).isEqualTo("claude-1/m-a");
    }

    @Test
    void prefixIsPinnedOnlyAfterACallThatUsedTheProviderCache() {
        LlmRouter r = router(true, 0.1); // a plain pick takes claude-1 (m-a)
        String system = "You are a careful assistant. ".repeat(10);
        LlmChatRequest first = req(system, "q1");
        ProviderResolution b = r.deployments().byId("claude-2").orElseThrow();
        // a resolve before the call does not pin the prefix
        assertThat(r.resolve(first).describe()).isEqualTo("claude-1/m-a");
        assertThat(r.resolve(req(system, "q2")).describe()).isEqualTo("claude-1/m-a");
        // a served call with no cache tokens does not pin either
        r.rePin(first, b, com.llmate.model.LlmUsage.of(100, 10));
        assertThat(r.resolve(req(system, "q3")).describe()).isEqualTo("claude-1/m-a");
        // a call that wrote the cache pins it to the deployment that served it
        r.rePin(first, b, new com.llmate.model.LlmUsage(100, 10, 110, 0, 90, 0));
        assertThat(r.resolve(req(system, "q4")).describe()).isEqualTo("claude-2/m-b");
    }

    @Test
    void tokenMinimumCountsTokensAndZeroMeansTheProviderFamilyMinimum() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setPromptCacheAffinity(true);
        props.getRouting().setPromptCacheMinTokens(0); // per provider family
        props.setModelList(new ArrayList<>(List.of(entry("m-a"), entry("m-b"))));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        LlmRouter r = new LlmRouter(new ProviderRegistry(List.of()), props, dr);
        // a 400-character prefix is about 100 tokens: far below the Anthropic 1 024 minimum
        assertThat(r.affinityKey(req("x".repeat(400), "q"))).isNull();
        // about 1 500 tokens (more than 1 024, less than Haiku's 2 048 is not tested here): pinned
        String big = "lorem ipsum dolor sit amet ".repeat(300);
        assertThat(r.affinityKey(req(big, "q"))).isNotNull();
        // an explicit token minimum applies to every model
        props.getRouting().setPromptCacheMinTokens(50);
        assertThat(r.affinityKey(req("x".repeat(400), "q"))).isNotNull();
        assertThat(LlmRouter.promptCacheMinTokensOf("claude-haiku-5-5")).isEqualTo(2048);
        assertThat(LlmRouter.promptCacheMinTokensOf("gpt-4o")).isEqualTo(1024);
        assertThat(LlmRouter.promptCacheMinTokensOf("mistral-large")).isNull();
    }

    @Test
    void shortPrefixAndDisabledFlagDoNothing() {
        LlmRouter r = router(true, 0.1);
        assertThat(r.affinityKey(req("short", "q"))).isNull();
        LlmRouter off = router(false, 0.1);
        assertThat(off.affinityKey(req("x".repeat(500), "q"))).isNull();
    }

    @Test
    void affinityGroupsNarrowTheChecksOfOneGroup() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityEnabled(true);
        props.getRouting().setPromptCacheAffinity(true);
        props.getRouting().setPromptCacheMinChars(100);
        props.getRouting().getAffinityGroups().put("claude", List.of("prompt-caching"));
        props.getRouting().getAffinityGroups().put("other", List.of("session"));
        props.setModelList(new ArrayList<>(List.of(entry("m-a"), entry("m-b"))));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        LlmRouter r = new LlmRouter(new ProviderRegistry(List.of()), props, dr);
        LlmChatRequest withSession = LlmChatRequest.builder().model("claude")
                .messages(List.of(new LlmMessage(MessageRole.SYSTEM, "s".repeat(200)), new LlmMessage(MessageRole.USER, "q")))
                .providerOptions(java.util.Map.of("session_id", "abc")).build();
        // claude: no session pin, but the prompt-prefix pin is kept
        assertThat(r.affinityKey(withSession)).startsWith(DeploymentRegistry.PROMPT_KEY);
        // other: only the session pin
        LlmChatRequest otherWithSession = LlmChatRequest.builder().model("other")
                .messages(withSession.getMessages()).providerOptions(java.util.Map.of("session_id", "abc")).build();
        assertThat(r.affinityKey(otherWithSession)).isEqualTo("abc");
        assertThat(r.affinityKey(LlmChatRequest.builder().model("other").messages(withSession.getMessages()).build())).isNull();
        // a group not listed keeps both switches
        LlmChatRequest plain = LlmChatRequest.builder().model("third").providerOptions(java.util.Map.of("session_id", "abc"))
                .messages(withSession.getMessages()).build();
        assertThat(r.affinityKey(plain)).isEqualTo("abc");
    }

    @Test
    void unknownAffinityCheckFailsAtStartup() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityEnabled(true);
        props.getRouting().getAffinityGroups().put("claude", List.of("bogus"));
        props.setModelList(new ArrayList<>(List.of(entry("m-a"))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1))
                .hasMessageContaining("affinity-groups.claude");
    }
}
