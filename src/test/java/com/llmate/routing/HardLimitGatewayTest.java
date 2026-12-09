package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code hard-limits}: the rpm window is taken atomically per attempt and a refusal says when to retry. */
class HardLimitGatewayTest {

    @Test
    void theSecondCallOverTheRpmLimitIsRefusedWithARetryAfter() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setHardLimits(true);
        var factory = new ParityPhaseATest.FakeFactory();
        var e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setRpm(1);
        props.setModelList(new ArrayList<>(List.of(e)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("g-1").thenOk("x");

        gateway.chat(request(null, "g"));
        assertThatThrownBy(() -> gateway.chat(request(null, "g")))
                .isInstanceOf(LlmRateLimitException.class)
                .satisfies(ex -> assertThat(((LlmRateLimitException) ex).retryAfter()).isNotNull()
                        .satisfies(d -> assertThat(d.toMillis()).isBetween(1L, 60_000L)));
        assertThat(factory.made.get("g-1").calls).hasSize(1); // the refused call never reached the provider
    }
}
