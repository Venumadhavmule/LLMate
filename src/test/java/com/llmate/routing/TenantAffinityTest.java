package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tenant affinity: a request without session or long prompt prefix is pinned by its tenant id. */
class TenantAffinityTest {

    private static LlmateProperties.ModelEntry entry(String model) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("claude");
        e.setModel(model);
        e.setBaseUrl("http://x");
        return e;
    }

    private static LlmChatRequest req(String tenant, String question) {
        return LlmChatRequest.builder().model("claude").tenantId(tenant)
                .messages(List.of(new LlmMessage(MessageRole.SYSTEM, "short"), new LlmMessage(MessageRole.USER, question)))
                .build();
    }

    private LlmRouter router(boolean on, Map<String, List<String>> groups) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setTenantAffinity(on);
        props.getRouting().setAffinityEnabled(true);
        props.getRouting().setAffinityGroups(new java.util.HashMap<>(groups));
        props.setModelList(new ArrayList<>(List.of(entry("m-a"), entry("m-b"))));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    @Test
    void tenantIsPinnedToTheDeploymentThatServedIt() {
        LlmRouter r = router(true, Map.of());
        // a plain pick at random 0.1 always takes claude-1 (m-a)
        r.rePin(req("acme", "q1"), r.deployments().byId("claude-2").orElseThrow());
        assertThat(r.resolve(req("acme", "q2")).describe()).isEqualTo("claude-2/m-b");
        assertThat(r.resolve(req("other", "q3")).describe()).isEqualTo("claude-1/m-a");
        assertThat(r.resolve(req(null, "q4")).describe()).isEqualTo("claude-1/m-a");
    }

    @Test
    void sessionKeyWinsOverTheTenant() {
        LlmRouter r = router(true, Map.of());
        LlmChatRequest withSession = LlmChatRequest.builder().model("claude").tenantId("acme")
                .providerOptions(Map.of("session_id", "s-1"))
                .messages(List.of(new LlmMessage(MessageRole.USER, "q"))).build();
        assertThat(r.affinityKey(withSession)).isEqualTo("s-1");
        assertThat(r.affinityKey(req("acme", "q"))).isEqualTo(DeploymentRegistry.TENANT_KEY + "acme");
    }

    @Test
    void offByDefaultAndAGroupListMustNameTheTenantCheck() {
        assertThat(router(false, Map.of()).affinityKey(req("acme", "q"))).isNull();
        // a group whose list leaves out "tenant" does not use it even when the switch is on
        assertThat(router(true, Map.of("claude", List.of("session"))).affinityKey(req("acme", "q"))).isNull();
        assertThat(router(true, Map.of("claude", List.of("tenant"))).affinityKey(req("acme", "q")))
                .isEqualTo(DeploymentRegistry.TENANT_KEY + "acme");
    }

    @Test
    void unknownCheckNamesTheTenantOptionInTheError() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setAffinityGroups(Map.of("claude", List.of("nope")));
        props.setModelList(new ArrayList<>(List.of(entry("m-a"))));
        assertThatThrownBy(() -> new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1))
                .hasMessageContaining("(session, prompt-caching, tenant)");
    }
}
