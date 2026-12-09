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
    void shortPrefixAndDisabledFlagDoNothing() {
        LlmRouter r = router(true, 0.1);
        assertThat(r.affinityKey(req("short", "q"))).isNull();
        LlmRouter off = router(false, 0.1);
        assertThat(off.affinityKey(req("x".repeat(500), "q"))).isNull();
    }
}
