package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LiteLLM {@code call_loop.rs weighted_failover_serves_every_failure_but_a_context_window_error}, the rate-limit case:
 * with weighted failover on, a failed deployment is served by its sibling. The context-window case is not ported:
 * LLMate tries siblings after a context-window error on purpose (their window may be larger).
 */
class WeightedFailoverTablesTest {

    private static LlmateProperties.ModelEntry entry(String name, String model) {
        var e = new LlmateProperties.ModelEntry();
        e.setName(name);
        e.setModel(model);
        e.setApiKey("k");
        e.setBaseUrl("http://x");
        return e;
    }

    private record Run(String served, int siblingCalls, int primaryCalls) { }

    private Run run(LlmFailureKind kind) {
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(entry("primary", "a"), entry("primary", "b"), entry("backup", "c"))));
        props.getRouting().setWeightedFailover(true);
        props.getRouting().getFallbackChains().put("primary", List.of("backup"));
        props.getRouting().getContextWindowFallbacks().put("unrelated", List.of("backup"));
        var factory = new ParityPhaseATest.FakeFactory();
        var first = new FakeAdapter("primary-1").thenFail(new LlmProviderException("x", "boom",
                kind == LlmFailureKind.RATE_LIMIT ? 429 : 400, kind, null, null));
        var sibling = new FakeAdapter("primary-2").thenOk("sibling");
        var backup = new FakeAdapter("backup-1").thenOk("backup");
        factory.made.put("primary-1", first);
        factory.made.put("primary-2", sibling);
        factory.made.put("backup-1", backup);
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        props.getRouting().getRetry().setNumRetries(0);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        String served;
        try {
            served = gateway.chat(request(null, "primary")).firstContent();
        } catch (RuntimeException e) {
            served = "error:" + e.getClass().getSimpleName();
        }
        return new Run(served, sibling.calls.size(), first.calls.size());
    }

    @Test
    void aRateLimitIsServedByTheSibling() {
        Run r = run(LlmFailureKind.RATE_LIMIT);
        assertThat(r.served()).isEqualTo("sibling");
        assertThat(r.primaryCalls()).isEqualTo(1);
    }
}
