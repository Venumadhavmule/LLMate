package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The dynamic queue in the blocking chat loop (real clock: the gate's first backoff is 1 s). */
class DynamicQueueGatewayTest {

    private static LlmException overloaded(int status) {
        return new LlmProviderException("openai", "overloaded", status, LlmFailureKind.fromStatus(status), null, null);
    }

    private static Rig rig(Duration queueTimeout, int retries, FakeAdapter... a) {
        return new Rig().configure(p -> {
            p.getRouting().getDynamicQueue().setEnabled(true);
            p.getRouting().getDynamicQueue().setMaxWaiting(4);
            p.getRouting().getDynamicQueue().setQueueTimeout(queueTimeout);
            p.getRouting().getRetry().setNumRetries(retries);
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getCooldown().setAllowedFails(0);
            p.getRouting().getFallbackChains().put("*", List.of("anthropic/c"));
        }).build(a);
    }

    @Test
    void a429CongestsTheDeploymentAndTheRetryWaitsForTheProbeWithoutCooldown() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(overloaded(429)).thenOk("after the probe");
        Rig r = rig(Duration.ofSeconds(10), 1, openai, new FakeAdapter("anthropic").thenOk("fallback"));
        long t0 = System.currentTimeMillis();
        var resp = r.gateway.chat(request("openai", "m"));
        long took = System.currentTimeMillis() - t0;
        assertThat(resp.firstContent()).isEqualTo("after the probe");
        assertThat(openai.calls).hasSize(2);
        assertThat(took).isGreaterThanOrEqualTo(900); // waited for the 1 s backoff before the probe
        assertThat(r.gateway.cooldowns().isCoolingDown("openai/m")).isFalse(); // the gate replaces the cooldown
    }

    @Test
    void anOverloadedDeploymentThatStaysCongestedEndsTheRequestWithoutFallback() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(overloaded(529));
        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("fallback");
        Rig r = rig(Duration.ofMillis(300), 1, openai, anthropic);
        assertThatThrownBy(() -> r.gateway.chat(request("openai", "m")))
                .isInstanceOf(LlmException.class).hasMessageContaining("Dynamic queue wait timed out");
        assertThat(openai.calls).hasSize(1); // the retry never got through the queue
        assertThat(anthropic.calls).isEmpty(); // terminal: no fallback
        assertThat(r.gateway.cooldowns().isCoolingDown("openai/m")).isFalse();
    }

    @Test
    void otherFailuresKeepTheirCooldownAndTheFallback() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(overloaded(500));
        Rig r = rig(Duration.ofSeconds(1), 0, openai, new FakeAdapter("anthropic").thenOk("fallback"));
        assertThat(r.gateway.chat(request("openai", "m")).firstContent()).isEqualTo("fallback");
        assertThat(r.gateway.cooldowns().isCoolingDown("openai/m")).isTrue();
    }

    @Test
    void maxWaitingIsRequiredWhenEnabledAndTheGaugesTrackTheState() {
        assertThatThrownBy(() -> new Rig().configure(p -> p.getRouting().getDynamicQueue().setEnabled(true)).build(new FakeAdapter("openai")))
                .hasMessageContaining("max-waiting");
        assertThatThrownBy(() -> new Rig().configure(p -> {
            p.getRouting().getDynamicQueue().setEnabled(true);
            p.getRouting().getDynamicQueue().setMaxWaiting(65);
        }).build(new FakeAdapter("openai"))).hasMessageContaining("1-64");

        var gate = new CongestionGate(CongestionGate.Settings.defaults(2), () -> 0L);
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var props = new com.llmate.config.LlmateProperties();
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        var dr = new DeploymentRegistry(props, new com.llmate.provider.ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.1);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class)).bindDynamicQueueGauges(gate, dr);
        String key = dr.deployments("g").get(0).id() + "/m";
        var state = reg.get("llmate.router.dynamic_queue.state").tag("target", key).gauge();
        assertThat(state.value()).isZero();
        var g = gate.admit(key, "a", 0, 1000);
        gate.report(key, "a", g, CongestionGate.Outcome.matchingFailure(0));
        assertThat(state.value()).isEqualTo(1.0);
        gate.admit(key, "b", 0, 1000);
        assertThat(reg.get("llmate.router.dynamic_queue.waiting").tag("target", key).gauge().value()).isEqualTo(1.0);
    }
}
