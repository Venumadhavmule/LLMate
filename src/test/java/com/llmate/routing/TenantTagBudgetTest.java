package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmBudgetExceededException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code tenant-budgets} and {@code tag-budgets}: the spend of a call counts against its tenant and tags. */
class TenantTagBudgetTest {

    private final ParityPhaseATest.FakeFactory factory = new ParityPhaseATest.FakeFactory();
    private LlmRouter router;
    private com.llmate.gateway.LlmGateway gateway;

    private void setup(java.util.function.Consumer<LlmateProperties> customise) {
        LlmateProperties props = new LlmateProperties();
        customise.accept(props);
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setInputCostPerMillion(1_000_000.0);
        e.setOutputCostPerMillion(3_000_000.0); // 4.0 per test call
        e.setTags(new java.util.LinkedHashSet<>(List.of("team-a", "team-b")));
        props.setModelList(new ArrayList<>(List.of(e)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        router = new LlmRouter(registry, props, dr);
        gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("g-1").thenOk("x");
    }

    private static LlmateProperties.Budget budget(double limit) {
        var b = new LlmateProperties.Budget();
        b.setLimit(limit);
        b.setPeriod(Duration.ofHours(1));
        return b;
    }

    private static LlmChatRequest as(String tenant, String... tags) {
        LlmChatRequest r = request(null, "g");
        r.setTenantId(tenant);
        if (tags.length > 0) {
            r.setProviderOptions(Map.of("tags", List.of(tags)));
        }
        return r;
    }

    @Test
    void aTenantOverItsBudgetIsRefusedWhileOthersAreServed() {
        setup(p -> p.getRouting().getTenantBudgets().put("acme", budget(3.0)));
        gateway.chat(as("acme"));
        assertThat(router.deployments().budgets().spent("tenant:acme")).isEqualTo(4.0);
        assertThatThrownBy(() -> gateway.chat(as("acme"))).isInstanceOf(LlmBudgetExceededException.class)
                .hasMessageContaining("tenant:acme");
        gateway.chat(as("other")); // no budget
        gateway.chat(as(null));
    }

    @Test
    void aTagOverItsBudgetRefusesTheRequestsCarryingIt() {
        setup(p -> p.getRouting().getTagBudgets().put("team-a", budget(3.0)));
        gateway.chat(as(null, "team-a"));
        assertThat(router.deployments().budgets().spent("tag:team-a")).isEqualTo(4.0);
        assertThatThrownBy(() -> gateway.chat(as(null, "team-a"))).isInstanceOf(LlmBudgetExceededException.class)
                .hasMessageContaining("tag:team-a");
        gateway.chat(as(null, "team-b")); // another tag is not affected
    }

    @Test
    void aBudgetNeedsAPositiveLimit() {
        assertThatThrownBy(() -> setup(p -> p.getRouting().getTenantBudgets().put("acme", budget(0))))
                .hasMessageContaining("tenant-budgets.acme");
    }
}
