package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmUsage;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.ok;
import static com.llmate.routing.RouterTestSupport.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Cost per call, router / deployment timeouts, immediate re-pick on retry. */
class ParityPhaseATest {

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

    private static LlmateProperties.ModelEntry entry(String name, String model) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName(name);
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setWeight(1.0);
        return e;
    }

    private static final class Setup {
        final LlmateProperties props = new LlmateProperties();
        final FakeFactory factory = new FakeFactory();
        final List<Duration> sleeps = new ArrayList<>();
        final RoutingMetrics metrics = RoutingMetrics.none();
        LlmRouter router;
        com.llmate.gateway.LlmGateway gateway;

        Setup(LlmateProperties.ModelEntry... entries) {
            props.setModelList(new ArrayList<>(List.of(entries)));
            ProviderRegistry registry = new ProviderRegistry(List.of());
            DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
            router = new LlmRouter(registry, props, dr);
            gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                    new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                    metrics, sleeps::add, () -> 0.0);
        }
    }

    @Test
    void listenerReceivesTheFinalRoutingDecisionOfACall() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setInputCostPerMillion(1_000_000.0);
        e.setOutputCostPerMillion(3_000_000.0);
        Setup s = new Setup(e);
        List<RoutingDecision> seen = new ArrayList<>();
        s.metrics.addListener(new RoutingListener() {
            @Override public void onDecision(RoutingDecision d) { seen.add(d); }
        });
        s.factory.made.get("g-1").thenOk("x");
        s.gateway.chat(request(null, "g"));
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).operation()).isEqualTo("chat");
        assertThat(seen.get(0).requested()).isEqualTo("g");
        assertThat(seen.get(0).served()).isNotNull();
        assertThat(seen.get(0).cost()).isEqualTo(4.0);
        assertThat(seen.get(0).error()).isNull();
    }

    @Test
    void listenerSeesEveryAttemptAndCacheHits() {
        Setup s = new Setup(entry("g", "m"));
        List<String> ev = new ArrayList<>();
        s.metrics.addListener(new RoutingListener() {
            @Override public void onAttempt(String t) { ev.add("attempt:" + t); }
            @Override public void onCacheHit(String g) { ev.add("hit:" + g); }
        });
        s.factory.made.get("g-1").thenOk("x");
        s.gateway.chat(request(null, "g"));
        s.metrics.cache(true, "g");
        assertThat(ev).hasSize(2);
        assertThat(ev.get(0)).startsWith("attempt:g-1");
        assertThat(ev.get(1)).isEqualTo("hit:g");
    }

    @Test
    void costCalculatorPricesInputAndOutputAndLeavesUnpricedNull() {
        var c = CostCalculator.of(new double[] {2.0, 10.0}, LlmUsage.of(1_000_000, 500_000));
        assertThat(c.input()).isEqualTo(2.0);
        assertThat(c.output()).isEqualTo(5.0);
        assertThat(c.total()).isEqualTo(7.0);
        assertThat(CostCalculator.of(null, LlmUsage.of(1, 1))).isNull();
        assertThat(CostCalculator.of(new double[] {1, 1}, null)).isNull();
    }

    @Test
    void responseCarriesTheCostOfTheServingDeployment() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setInputCostPerMillion(1_000_000.0);   // 1 USD per token
        e.setOutputCostPerMillion(3_000_000.0);  // 3 USD per token
        Setup s = new Setup(e);
        s.factory.made.get("g-1").thenOk("x"); // usage 1 + 1 tokens
        LlmChatResponse r = s.gateway.chat(request(null, "g"));
        assertThat(r.getCost()).isEqualTo(4.0);
        assertThat(r.getModelGroup()).isEqualTo("g");
        assertThat(r.getDurationMs()).isNotNull();
    }

    @Test
    void costOfServedSplitsInputAndOutput() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setInputCostPerMillion(1_000_000.0);
        e.setOutputCostPerMillion(3_000_000.0);
        Setup s = new Setup(e);
        var c = s.gateway.costOfServed("g-1/m", com.llmate.model.LlmUsage.of(2, 1));
        assertThat(c.input()).isEqualTo(2.0);
        assertThat(c.output()).isEqualTo(3.0);
        assertThat(s.gateway.costOfServed("nope", com.llmate.model.LlmUsage.of(1, 1))).isNull();
    }

    @Test
    void wildcardPatternCreatesTheGroupOnDemandWithTheMatchedPartSubstituted() {
        Setup s = new Setup(entry("gpt-*", "openai/gpt-*"), entry("*", "other/*"), entry("fixed", "m"));
        var d = s.router.deployments();
        assertThat(d.isGroup("fixed")).isTrue();
        assertThat(d.isGroup("claude-3")).isTrue();                  // only "*" matches it
        assertThat(d.deployments("claude-3").get(0).model()).isEqualTo("other/claude-3");
        assertThat(d.isGroup("GPT-4o")).isTrue();                     // most specific pattern wins, case-insensitive
        assertThat(d.deployments("gpt-4o").get(0).model()).isEqualTo("openai/gpt-4o");
        s.factory.made.get("gpt-4o-1").thenOk("hi");
        LlmChatResponse r = s.gateway.chat(request(null, "gpt-4o"));
        assertThat(r.getServedBy()).isEqualTo("gpt-4o-1/openai/gpt-4o");
        assertThat(DeploymentRegistry.capture("gpt-*", "gpt-4")).isEqualTo("4");
        assertThat(DeploymentRegistry.capture("gpt-*", "claude")).isNull();
    }

    @Test
    void explicitGroupWinsOverAPatternAndBadPatternIsRejected() {
        Setup s = new Setup(entry("*", "other/*"), entry("g", "m"));
        assertThat(s.router.deployments().deployments("g").get(0).model()).isEqualTo("m");
        LlmateProperties.ModelEntry bad = entry("a*b*", "m");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new Setup(bad));
    }

    @Test
    void unpricedDeploymentHasNoCost() {
        Setup s = new Setup(entry("g", "my-private-model"));
        s.factory.made.get("g-1").thenOk("x");
        assertThat(s.gateway.chat(request(null, "g")).getCost()).isNull();
    }

    @Test
    void blendedPriceIsUsedForBothDirections() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setCostPerMillionTokens(2.0);
        Setup s = new Setup(e);
        s.factory.made.get("g-1").then(() -> new LlmChatResponse("i", "g-1", "m",
                List.of(new com.llmate.model.LlmChoice(0, com.llmate.model.LlmMessage.assistant("x"), "stop")),
                LlmUsage.of(500_000, 500_000), java.time.Instant.now()));
        assertThat(s.gateway.chat(request(null, "g")).getCost()).isEqualTo(2.0);
    }

    @Test
    void negativePriceOrTimeoutIsRejectedAtStartup() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setInputCostPerMillion(-1.0);
        assertThatThrownBy(() -> new Setup(e)).hasMessageContaining("input-cost-per-million");
        LlmateProperties.ModelEntry t = entry("g", "m");
        t.setTimeout(Duration.ZERO);
        assertThatThrownBy(() -> new Setup(t)).hasMessageContaining("timeout");
    }

    @Test
    void retryMovesToTheSiblingDeploymentWithoutSleeping() {
        Setup s = new Setup(entry("g", "m-a"), entry("g", "m-b"));
        s.props.getRouting().getRetry().setNumRetries(2);
        s.factory.made.get("g-1").thenFail(new LlmProviderException("g-1", "boom", 500));
        s.factory.made.get("g-2").thenOk("from-b");
        LlmChatResponse r = s.gateway.chat(request(null, "g"));
        assertThat(r.getServedBy()).isEqualTo("g-2/m-b");
        assertThat(s.sleeps).isEmpty();
        assertThat(r.getRetries()).isEqualTo(1);
        assertThat(r.getFallbackDepth()).isZero();
        assertThat(s.factory.made.get("g-1").calls).hasSize(1);
    }

    @Test
    void soleDeploymentStillBacksOffAndRetriesItself() {
        Setup s = new Setup(entry("g", "m-a"));
        s.props.getRouting().getRetry().setNumRetries(1);
        s.factory.made.get("g-1").thenFail(new LlmProviderException("g-1", "boom", 500)).thenOk("again");
        LlmChatResponse r = s.gateway.chat(request(null, "g"));
        assertThat(r.getServedBy()).isEqualTo("g-1/m-a");
        assertThat(s.sleeps).hasSize(1);
        assertThat(r.getRetries()).isEqualTo(1);
    }

    @Test
    void deploymentNumRetriesOverridesRouterPolicyButNotRequest() {
        LlmateProperties.ModelEntry e = entry("g", "m-a");
        e.setNumRetries(1);
        Setup s = new Setup(e);
        s.props.getRouting().getRetry().setNumRetries(0);
        s.factory.made.get("g-1").thenFail(new LlmProviderException("g-1", "boom", 500)).thenOk("again");
        assertThat(s.gateway.chat(request(null, "g")).getRetries()).isEqualTo(1);

        LlmateProperties.ModelEntry e2 = entry("h", "m-a");
        e2.setNumRetries(1);
        Setup s2 = new Setup(e2);
        s2.factory.made.get("h-1").thenFail(new LlmProviderException("h-1", "boom", 500)).thenOk("again");
        var req = request(null, "h");
        req.setProviderOptions(Map.of("num_retries", 0));
        assertThatThrownBy(() -> s2.gateway.chat(req)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void deploymentMaxInputTokensRejectsAnOversizedPrompt() {
        LlmateProperties.ModelEntry e = entry("g", "my-private-model");
        e.setMaxInputTokens(10);
        Setup s = new Setup(e);
        s.factory.made.get("g-1").thenOk("x");
        var req = request(null, "g");
        req.getMessages().set(0, com.llmate.model.LlmMessage.user("word ".repeat(2000)));
        assertThatThrownBy(() -> s.gateway.chat(req)).hasMessageContaining("context window");
        assertThat(s.router.deployments().maxInputTokensOf(
                s.router.deployments().deployments("g").get(0))).isEqualTo(10);
    }

    @Test
    void modelInfoKeyGivesAPrivateModelItsCataloguePrice() {
        LlmateProperties.ModelEntry e = entry("g", "my-private-model");
        e.setModelInfoKey("gpt-4o");
        Setup s = new Setup(e);
        var d = s.router.deployments().deployments("g").get(0);
        assertThat(s.router.deployments().maxInputTokensOf(d)).isEqualTo(128000);
        assertThat(s.router.deployments().info(d)).isPresent();

        LlmateProperties.ModelEntry bad = entry("g", "m");
        bad.setModelInfoKey("no-such-model-anywhere");
        assertThatThrownBy(() -> new Setup(bad)).hasMessageContaining("model-info-key");
    }

    @Test
    void apiBaseIsExposedAsHostOnlyAndServedByMapsToTheDeployment() {
        assertThat(DeploymentRegistry.apiBaseHost("https://user:pw@api.example.com:8443/v1/x?key=secret"))
                .isEqualTo("https://api.example.com:8443");
        assertThat(DeploymentRegistry.apiBaseHost("not a url")).isNull();
        assertThat(DeploymentRegistry.apiBaseHost(null)).isNull();
        Setup s = new Setup(entry("g", "m"));
        assertThat(s.router.deployments().deploymentOfServedBy("g-1/m")).isPresent();
        assertThat(s.router.deployments().deploymentOfServedBy("openai/gpt-4o")).isEmpty();
    }

    @Test
    void negativeDeploymentNumRetriesIsRejected() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setNumRetries(-1);
        assertThatThrownBy(() -> new Setup(e)).hasMessageContaining("num-retries");
    }

    @Test
    void deploymentTimeoutBoundsTheCallAndRouterTimeoutIsTheDefault() {
        LlmateProperties.ModelEntry slow = entry("g", "m");
        slow.setTimeout(Duration.ofMillis(50));
        Setup s = new Setup(slow);
        s.props.getRouting().getRetry().setNumRetries(0);
        s.factory.made.get("g-1").then(() -> {
            sleepQuietly(2000);
            return ok("g-1", "late");
        });
        assertThatThrownBy(() -> s.gateway.chat(request(null, "g"))).hasMessageContaining("timed out");

        Setup d = new Setup(entry("g", "m"));
        d.props.getRouting().setTimeout(Duration.ofMillis(50));
        d.props.getRouting().getRetry().setNumRetries(0);
        d.factory.made.get("g-1").then(() -> {
            sleepQuietly(2000);
            return ok("g-1", "late");
        });
        assertThatThrownBy(() -> d.gateway.chat(request(null, "g"))).hasMessageContaining("timed out");
    }

    @Test
    void timeoutRecordsAPenaltyLatencySample() {
        LlmateProperties.ModelEntry slow = entry("g", "m");
        slow.setTimeout(Duration.ofMillis(50));
        Setup s = new Setup(slow);
        s.props.getRouting().getRetry().setNumRetries(0);
        s.props.getRouting().getStrategyArgs().put("timeout-penalty-ms", 30000.0);
        s.factory.made.get("g-1").then(() -> {
            sleepQuietly(2000);
            return ok("g-1", "late");
        });
        assertThatThrownBy(() -> s.gateway.chat(request(null, "g"))).hasMessageContaining("timed out");
        assertThat(s.router.deployments().stats().latency("g-1/m")).isEqualTo(30000.0);
    }

    @Test
    void requestTimeoutWinsOverDeploymentTimeout() {
        LlmateProperties.ModelEntry e = entry("g", "m");
        e.setTimeout(Duration.ofMillis(50));
        Setup s = new Setup(e);
        s.props.getRouting().getRetry().setNumRetries(0);
        s.factory.made.get("g-1").then(() -> {
            sleepQuietly(200);
            return ok("g-1", "ok-in-time");
        });
        var req = request(null, "g");
        req.setProviderOptions(Map.of("timeout", 5));
        assertThat(s.gateway.chat(req).firstContent()).isEqualTo("ok-in-time");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
