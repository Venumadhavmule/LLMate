package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmUsage;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;

/** Stream usage feeding the deployment counters, and the opt-in routing summary event. */
class StreamParityTest {

    static final class FakeFactory implements ProviderClientFactory {
        final Map<String, FakeAdapter> made = new java.util.LinkedHashMap<>();

        @Override
        public String providerType() {
            return "openai-compatible";
        }

        @Override
        public LlmProviderAdapter create(Deployment d) {
            return made.computeIfAbsent(d.id(), FakeAdapter::new);
        }
    }

    private final LlmateProperties props = new LlmateProperties();
    private final FakeFactory factory = new FakeFactory();
    private LlmRouter router;
    private com.llmate.gateway.LlmGateway gateway;

    private void setup() {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setInputCostPerMillion(1_000_000.0);
        e.setOutputCostPerMillion(2_000_000.0);
        props.setModelList(new ArrayList<>(List.of(e)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        router = new LlmRouter(registry, props, dr);
        gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
    }

    private static Flux<LlmStreamChunk> streamWithUsage() {
        return Flux.just(LlmStreamChunk.token("s", "g-1", "m", "he"),
                LlmStreamChunk.token("s", "g-1", "m", "llo"),
                LlmStreamChunk.done("s", "g-1", "m", LlmUsage.of(3, 2)));
    }

    @Test
    void deploymentStreamUsageFalseTurnsOffTheUsageRequest() {
        props.setModelList(new ArrayList<>(List.of(entryNoUsage())));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        router = new LlmRouter(registry, props, dr);
        gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("g-1").thenStream(StreamParityTest::streamWithUsage);
        gateway.chatStream(request(null, "g")).collectList().block();
        var sent = factory.made.get("g-1").calls.get(0);
        assertThat(com.llmate.provider.StreamUsage.disabled(sent)).isTrue();
        assertThat(com.llmate.provider.StreamUsage.disabled(request(null, "g"))).isFalse();
    }

    private static LlmateProperties.ModelEntry entryNoUsage() {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setStreamUsage(false);
        return e;
    }

    @Test
    void streamTokensAreCountedOnTheDeployment() {
        setup();
        factory.made.get("g-1").thenStream(StreamParityTest::streamWithUsage);
        gateway.chatStream(request(null, "g")).collectList().block();
        assertThat(router.deployments().stats().tokensLastMinute("g-1/m")).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void routingEventEndsTheStreamOnlyWhenAsked() {
        setup();
        factory.made.get("g-1").thenStream(StreamParityTest::streamWithUsage);
        var plain = gateway.chatStream(request(null, "g")).collectList().block();
        assertThat(plain).noneMatch(c -> c.getProviderOptions() != null && c.getProviderOptions().containsKey("routing"));

        var req = request(null, "g");
        req.setProviderOptions(Map.of("include_routing", true));
        var chunks = gateway.chatStream(req).collectList().block();
        LlmStreamChunk last = chunks.get(chunks.size() - 1);
        Map<String, Object> routing = (Map<String, Object>) last.getProviderOptions().get("routing");
        assertThat(routing.get("servedBy")).isEqualTo("g-1/m");
        assertThat(routing.get("modelGroup")).isEqualTo("g");
        assertThat(routing.get("retries")).isEqualTo(0);
        // 3 prompt tokens at 1 per token + 2 completion tokens at 2 per token
        assertThat((Double) routing.get("cost")).isEqualTo(7.0);
        assertThat(last.getDeltaContent()).isEmpty();
    }

    @Test
    void exposeDecisionSendsRoutingEventByDefaultUnlessDisabled() {
        setup();
        props.getRouting().setExposeDecision(true);
        factory.made.get("g-1").thenStream(StreamParityTest::streamWithUsage);
        var chunks = gateway.chatStream(request(null, "g")).collectList().block();
        assertThat(chunks.get(chunks.size() - 1).getProviderOptions()).containsKey("routing");
        factory.made.get("g-1").thenStream(StreamParityTest::streamWithUsage);
        var req = request(null, "g");
        req.setProviderOptions(Map.of("include_routing", false));
        var off = gateway.chatStream(req).collectList().block();
        assertThat(off).noneMatch(c -> c.getProviderOptions() != null && c.getProviderOptions().containsKey("routing"));
    }

    @Test
    void streamFailureBeforeContentRepicksTheSiblingWithoutFallbackDepth() {
        LlmateProperties.ModelEntry a = new LlmateProperties.ModelEntry();
        a.setName("g");
        a.setModel("m-a");
        a.setBaseUrl("http://x");
        a.setWeight(1.0);
        LlmateProperties.ModelEntry b = new LlmateProperties.ModelEntry();
        b.setName("g");
        b.setModel("m-b");
        b.setBaseUrl("http://x");
        b.setWeight(1.0);
        props.setModelList(new ArrayList<>(List.of(a, b)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        router = new LlmRouter(registry, props, dr);
        gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("g-1").thenStream(() -> Flux.error(
                new com.llmate.exception.LlmProviderException("g-1", "boom", 500)));
        factory.made.get("g-2").thenStream(() -> Flux.just(LlmStreamChunk.token("s", "g-2", "m-b", "ok"),
                LlmStreamChunk.done("s", "g-2", "m-b", LlmUsage.of(1, 1))));
        var req = request(null, "g");
        req.setProviderOptions(Map.of("include_routing", true));
        var chunks = gateway.chatStream(req).collectList().block(java.time.Duration.ofSeconds(5));
        assertThat(chunks).noneMatch(c -> c.getProviderOptions() != null && c.getProviderOptions().containsKey("fallback_notice"));
        @SuppressWarnings("unchecked")
        Map<String, Object> routing = (Map<String, Object>) chunks.get(chunks.size() - 1).getProviderOptions().get("routing");
        assertThat(routing.get("fallbackDepth")).isEqualTo(0);
        assertThat(routing.get("retries")).isEqualTo(1);
        assertThat(routing.get("servedBy")).isEqualTo("g-2/m-b");
    }

    @Test
    @SuppressWarnings("unchecked")
    void routingSummaryIsSentBeforeTheErrorOfAFailedStream() {
        setup();
        factory.made.get("g-1").thenStream(() -> Flux.error(
                new com.llmate.exception.LlmProviderException("g-1", "boom", 400)));
        var req = request(null, "g");
        req.setProviderOptions(Map.of("include_routing", true));
        List<LlmStreamChunk> seen = new ArrayList<>();
        var result = gateway.chatStream(req).doOnNext(seen::add).materialize().collectList().block(java.time.Duration.ofSeconds(5));
        assertThat(result.get(result.size() - 1).isOnError()).isTrue();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).getProviderOptions()).containsKey("routing");
    }

    @Test
    void blockingChatCanCarryCandidatesAndStrategy() {
        LlmateProperties.ModelEntry a = new LlmateProperties.ModelEntry();
        a.setName("g");
        a.setModel("m-a");
        a.setBaseUrl("http://x");
        a.setWeight(1.0);
        props.setModelList(new ArrayList<>(List.of(a)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        router = new LlmRouter(registry, props, dr);
        gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("g-1").thenOk("hi");
        var plain = gateway.chat(request(null, "g"));
        assertThat(plain.getCandidates()).isNull();
        var req = request(null, "g");
        req.setProviderOptions(Map.of("include_routing", true));
        var r = gateway.chat(req);
        assertThat(r.getCandidates()).containsExactly(Map.of("key", "g-1/m-a", "status", "eligible"));
        assertThat(r.getStrategy()).isNotBlank();
        assertThat(com.llmate.dto.ChatResponseDto.routingOf(r)).containsKeys("candidates", "strategy");
    }
}
