package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Cooldown rule and its use for fallback targets. */
class CooldownsTest {

    private static LlmException err(int status, LlmFailureKind k) {
        return new LlmProviderException("openai", "boom", status, k, null, null);
    }

    private static Rig rig(FakeAdapter... a) {
        return new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getCooldown().setAllowedFails(2);
            p.getRouting().getRetry().setNumRetries(0);
            p.getRouting().getFallbackChains().put("*", List.of("anthropic/c"));
        }).build(a);
    }

    @Test
    void rateLimitCoolsDownAtOnceThenExpires() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"), new FakeAdapter("anthropic").thenOk("y"));
        AtomicLong now = new AtomicLong(1000);
        Cooldowns c = r.gateway.cooldowns();
        c.setClock(now::get);
        c.onFailure("anthropic/c", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(c.isCoolingDown("anthropic/c")).isTrue();
        now.addAndGet(5001);
        assertThat(c.isCoolingDown("anthropic/c")).isFalse();
    }

    @Test
    void routingListenersSeeCooldownsAndFailuresAndABrokenListenerIsIgnored() {
        RoutingMetrics m = RoutingMetrics.none();
        List<String> events = new java.util.ArrayList<>();
        m.addListener(new RoutingListener() {
            @Override public void onCooldown(String t, Duration d, LlmFailureKind k) { throw new IllegalStateException("boom"); }
        });
        m.addListener(new RoutingListener() {
            @Override public void onCooldown(String t, Duration d, LlmFailureKind k) { events.add("cool:" + t + ":" + k.configKey()); }
            @Override public void onFailure(String t, LlmFailureKind k) { events.add("fail:" + t); }
        });
        var props = new com.llmate.config.LlmateProperties();
        props.getRouting().getCooldown().setEnabled(true);
        Cooldowns c = new Cooldowns(props);
        c.setCooldownListener(m::cooldown);
        c.onFailure("a/m", err(429, LlmFailureKind.RATE_LIMIT));
        m.failure("a/m", LlmFailureKind.RATE_LIMIT);
        assertThat(events).containsExactly("cool:a/m:" + LlmFailureKind.RATE_LIMIT.configKey(), "fail:a/m");
    }

    @Test
    void deploymentLatencyAndCooldownMetersAreRecorded() {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        RoutingMetrics m = new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        m.deploymentLatency("a/m", 120, false);
        m.deploymentLatency("a/m", 30, true);
        m.cooldown("a/m", Duration.ofSeconds(5), LlmFailureKind.RATE_LIMIT);
        assertThat(reg.get("llmate.router.deployment.latency").tag("target", "a/m").timer().count()).isEqualTo(1);
        assertThat(reg.get("llmate.router.deployment.ttft").timer().totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(30.0);
        assertThat(reg.get("llmate.router.cooldowns").counter().count()).isEqualTo(1.0);
    }

    @Test
    void failureAndRetryCountersCarryTheGroup() {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        RoutingMetrics m = new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        m.failure("g-1", "g", LlmFailureKind.RATE_LIMIT);
        m.retry("g-1", "g", LlmFailureKind.RATE_LIMIT);
        m.failure("plain", LlmFailureKind.RATE_LIMIT);
        m.served("g-2/m", "g", 1);
        m.fallback("g-1/m", "g-2/m", "g", LlmFailureKind.RATE_LIMIT);
        assertThat(reg.get("llmate.router.served").tag("group", "g").counter().count()).isEqualTo(1.0);
        assertThat(reg.get("llmate.router.fallbacks").tag("group", "g").counter().count()).isEqualTo(1.0);
        assertThat(reg.get("llmate.router.failures").tag("group", "g").counter().count()).isEqualTo(1.0);
        assertThat(reg.get("llmate.router.failures").tag("group", "-").counter().count()).isEqualTo(1.0);
        assertThat(reg.get("llmate.router.retries").tag("provider", "g-1").tag("group", "g").counter().count()).isEqualTo(1.0);
    }

    @Test
    void complexityCounterIsPerTier() {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        RoutingMetrics m = new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        m.complexity("simple");
        m.complexity("simple");
        assertThat(reg.get("llmate.router.complexity").tag("tier", "simple").counter().count()).isEqualTo(2.0);
    }

    @Test
    void costCounterSumsPricedCallsPerModel() {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        RoutingMetrics m = new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        m.cost("openai", "gpt", 0.5);
        m.cost("openai", "gpt", 0.25);
        m.cost("openai", "gpt", 0);
        m.cost("openai", "gpt", 2.0, "acme");
        assertThat(reg.get("llmate.cost.total").tag("tenant", "acme").counter().count()).isEqualTo(2.0);
        assertThat(reg.get("llmate.cost.total").tag("model", "gpt").tag("deployment", "openai/gpt").counters().stream().filter(c -> c.getId().getTag("tenant") == null).findFirst().get().count()).isEqualTo(0.75);
        m.cache(true, "fast");
        m.cache(false);
        assertThat(reg.get("llmate.cache.hits").tag("group", "fast").counter().count()).isEqualTo(1.0);
        assertThat(reg.get("llmate.cache.misses").counter().count()).isEqualTo(1.0);
    }

    @Test
    void cooldownGaugesFollowTheCooldownState() {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        var props = new com.llmate.config.LlmateProperties();
        props.getRouting().getCooldown().setEnabled(true);
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setRpm(5);
        props.setModelList(new java.util.ArrayList<>(java.util.List.of(e)));
        var dr = new DeploymentRegistry(props, new com.llmate.provider.ProviderRegistry(java.util.List.of()),
                java.util.List.of(new com.llmate.provider.ProviderClientFactory() {
                    public String providerType() { return "openai-compatible"; }
                    public com.llmate.provider.LlmProviderAdapter create(Deployment d) {
                        return new RouterTestSupport.FakeAdapter(d.id());
                    }
                }), () -> 0.0);
        var cd = new Cooldowns(props);
        new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class))
                .bindCooldownGauges(cd, dr);
        assertThat(reg.get("llmate.router.deployment.state").tag("target", "g-1/m").gauge().value()).isEqualTo(1.0);
        assertThat(reg.get("llmate.router.cooldowns.active").gauge().value()).isEqualTo(0.0);
        assertThat(reg.get("llmate.router.deployment.remaining.requests").tag("target", "g-1/m").gauge().value()).isEqualTo(5.0);
        dr.stats().begin("g-1/m");
        assertThat(reg.get("llmate.router.deployment.remaining.requests").tag("target", "g-1/m").gauge().value()).isEqualTo(4.0);
        assertThat(reg.find("llmate.router.deployment.remaining.tokens").gauge()).isNull(); // no tpm cap
        cd.onFailure("g-1/m", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(reg.get("llmate.router.deployment.state").tag("target", "g-1/m").gauge().value()).isEqualTo(0.0);
        assertThat(reg.get("llmate.router.cooldowns.active").gauge().value()).isEqualTo(1.0);
    }

    @Test
    void cooledPlainPrimaryIsSkippedForItsFallbackChain() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("y");
        Rig r = rig(openai, anthropic);
        r.gateway.cooldowns().onFailure("openai/gpt-4o", err(429, LlmFailureKind.RATE_LIMIT));
        var res = r.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").build());
        assertThat(openai.calls).isEmpty();
        assertThat(res.getServedBy()).isEqualTo("anthropic/c");
        assertThat(res.getFallbackDepth()).isEqualTo(1);
    }

    @Test
    void cooledPrimaryWithNoHealthyFallbackIsStillTried() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("y");
        Rig r = rig(openai, anthropic);
        r.gateway.cooldowns().onFailure("openai/gpt-4o", err(429, LlmFailureKind.RATE_LIMIT));
        r.gateway.cooldowns().onFailure("anthropic/c", err(429, LlmFailureKind.RATE_LIMIT));
        var res = r.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").build());
        assertThat(res.getServedBy()).isEqualTo("openai/gpt-4o");
    }

    @Test
    void deploymentCooldownTimeWinsOverRetryAfterAndDefault() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        AtomicLong now = new AtomicLong(1000);
        Cooldowns c = r.gateway.cooldowns();
        c.setClock(now::get);
        c.setKeyCooldown("d1", java.time.Duration.ofSeconds(30));
        c.onFailure("d1", err(429, LlmFailureKind.RATE_LIMIT));
        now.addAndGet(20_000);
        assertThat(c.isCoolingDown("d1")).isTrue();
        now.addAndGet(10_001);
        assertThat(c.isCoolingDown("d1")).isFalse();
    }

    @Test
    void soloDeploymentCoolsOnlyWhenBusyAndEverythingFailed() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        Cooldowns c = r.gateway.cooldowns();
        c.markSolo("d1");
        c.onFailure("d1", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(c.isCoolingDown("d1")).isFalse();
        for (int i = 0; i < 1000; i++) {
            c.onFailure("d1", err(429, LlmFailureKind.RATE_LIMIT));
        }
        assertThat(c.isCoolingDown("d1")).isTrue();
    }

    @Test
    void otherFailuresNeedMoreThanAllowedFails() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        Cooldowns c = r.gateway.cooldowns();
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        assertThat(c.isCoolingDown("k")).isFalse();
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        assertThat(c.isCoolingDown("k")).isTrue();
        c.onSuccess("k");
        assertThat(c.isCoolingDown("k")).isFalse();
    }

    @Test
    void connectionAndBadRequestNeverCoolDown() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        Cooldowns c = r.gateway.cooldowns();
        for (int i = 0; i < 10; i++) {
            c.onFailure("k", err(-1, LlmFailureKind.CONNECTION));
            c.onFailure("k", err(400, LlmFailureKind.BAD_REQUEST));
        }
        assertThat(c.isCoolingDown("k")).isFalse();
    }

    @Test
    void coolingFallbackIsSkippedWhenAHealthyOneExistsAndACooledPrimaryIsSkippedToo() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err(500, LlmFailureKind.INTERNAL_SERVER));
        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("y");
        FakeAdapter mistral = new FakeAdapter("mistral").thenOk("z");
        Rig r = new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getRetry().setNumRetries(0);
            p.getRouting().getFallbackChains().put("*", List.of("anthropic/c", "mistral/d"));
        }).build(openai, anthropic, mistral);
        r.gateway.cooldowns().onFailure("anthropic/c", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(r.gateway.chat(request("openai", "m")).getServedBy()).isEqualTo("mistral/d");
        assertThat(anthropic.calls).isEmpty();
        // the primary itself is cooling and a healthy fallback exists: it is not called (4.2)
        openai.thenOk("ok");
        r.gateway.cooldowns().onFailure("openai/m", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(r.gateway.chat(request("openai", "m")).getServedBy()).isEqualTo("mistral/d");
        assertThat(openai.calls).hasSize(1);
    }

    @Test
    void aCooledPrimaryIsSkippedOnStreamsToo() {
        FakeAdapter openai = new FakeAdapter("openai").thenStream(() -> tokens("openai", "no"));
        FakeAdapter mistral = new FakeAdapter("mistral").thenStream(() -> tokens("mistral", "yes"));
        Rig r = new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getFallbackChains().put("*", List.of("mistral/d"));
        }).build(openai, mistral);
        r.gateway.cooldowns().onFailure("openai/m", err(429, LlmFailureKind.RATE_LIMIT));
        var chunks = r.gateway.chatStream(request("openai", "m")).collectList().block();
        assertThat(openai.calls).isEmpty();
        assertThat(mistral.calls).hasSize(1);
        assertThat(chunks).anyMatch(c -> "yes".equals(c.getDeltaContent()));
    }

    @Test
    void safetyNetTriesCoolingFallbacksWhenAllAreCooling() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err(500, LlmFailureKind.INTERNAL_SERVER));
        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("y");
        Rig r = rig(openai, anthropic);
        r.gateway.cooldowns().onFailure("anthropic/c", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(r.gateway.chat(request("openai", "m")).getServedBy()).isEqualTo("anthropic/c");
        assertThat(anthropic.calls).hasSize(1);
    }

    @Test
    void chatModeProbesWithAOneTokenChatInsteadOfTheAvailabilityCall() {
        FakeAdapter ollama = new FakeAdapter("ollama").thenFail(err(500, LlmFailureKind.INTERNAL_SERVER));
        Rig r = new Rig().configure(p -> {
            p.getRouting().getHealthCheck().setEnabled(true);
            p.getRouting().getHealthCheck().setMode("chat");
        }).build(ollama);
        HealthChecker hc = new HealthChecker(r.registry, r.gateway.cooldowns(), r.props);
        hc.chatProbeModels(id -> "tiny");
        hc.runOnce();   // isAvailable() is true, but the chat fails: unhealthy
        assertThat(ollama.calls).hasSize(1);
        assertThat(ollama.calls.get(0).getModel()).isEqualTo("tiny");
        assertThat(ollama.calls.get(0).getMaxTokens()).isEqualTo(1);
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isTrue();
    }

    @Test
    void healthCheckMarksAnUnhealthyProviderAsCoolingAndClearsItWhenBack() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        Rig r = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(openai, ollama);
        HealthChecker hc = new HealthChecker(r.registry, r.gateway.cooldowns(), r.props);
        ollama.available = false;
        hc.runOnce();
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isTrue();
        assertThat(r.gateway.cooldowns().isCoolingDown("openai/gpt-4o")).isFalse();
        ollama.available = true;
        hc.runOnce();
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isFalse();
    }

    @Test
    void onlyOneInstanceProbesAndTheOthersReadItsResultFromTheStore() {
        var store = new com.llmate.store.InMemorySharedStore(System::currentTimeMillis);
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        ollama.available = false;
        Rig r = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(new FakeAdapter("openai").thenOk("x"), ollama);
        HealthChecker leader = new HealthChecker(r.registry, r.gateway.cooldowns(), r.props);
        leader.useSharedStore(store);
        leader.runOnce();
        assertThat(store.get("health:ollama")).isPresent();
        // a second instance with its own cooldowns and a provider that would answer "available": it must not probe
        FakeAdapter ollama2 = new FakeAdapter("ollama").thenOk("y");
        ollama2.available = true;
        Rig r2 = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(new FakeAdapter("openai").thenOk("x"), ollama2);
        HealthChecker follower = new HealthChecker(r2.registry, r2.gateway.cooldowns(), r2.props);
        follower.useSharedStore(store);
        follower.runOnce();
        assertThat(follower.results()).filteredOn(x -> x.id().equals("ollama")).extracting(HealthChecker.Result::healthy).containsExactly(false);
        assertThat(r2.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isTrue();
    }

    @Test
    void healthResultsAreStoredAndSkippedIdsAreNotProbed() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        ollama.available = false;
        Rig r = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(openai, ollama);
        HealthChecker hc = new HealthChecker(r.registry, r.gateway.cooldowns(), r.props, id -> id.equals("openai"));
        hc.runOnce();
        assertThat(hc.results()).extracting(HealthChecker.Result::id).containsExactly("ollama");
        assertThat(hc.results().get(0).healthy()).isFalse();
        assertThat(hc.results().get(0).error()).isNotNull();
        assertThat(hc.results().get(0).checkedAtMillis()).isPositive();
    }

    @Test
    void withHealthChecksTheFallbackListUsesTheStoredResultNotAProbe() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        ollama.available = false;                       // a probe would say "down" ...
        Rig r = new Rig().configure(p -> {
            p.getRouting().getHealthCheck().setEnabled(true);
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getRouting().setFallbacks(List.of("ollama/llama3.2"));
        }).build(openai, ollama);
        // ... but no check has run yet, so the stored state says healthy and the entry is used
        assertThat(r.router.resolveFallbacks()).extracting(ProviderResolution::describe).containsExactly("ollama/llama3.2");
        new HealthChecker(r.registry, r.gateway.cooldowns(), r.props).runOnce();
        assertThat(r.router.resolveFallbacks()).isEmpty();
    }

    @Test
    void statusAvailabilityUsesTheStoredResultWhenHealthChecksAreOn() {
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        ollama.available = false;
        Rig on = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(ollama);
        assertThat(on.gateway.cooldowns().isAvailable(ollama)).isTrue();   // no check yet: stored state is healthy
        new HealthChecker(on.registry, on.gateway.cooldowns(), on.props).runOnce();
        assertThat(on.gateway.cooldowns().isAvailable(ollama)).isFalse();
        Rig off = new Rig().build(ollama);
        assertThat(off.gateway.cooldowns().isAvailable(ollama)).isFalse(); // probe, as before
    }

    @Test
    void disabledByDefaultRecordsNothing() {
        Rig r = new Rig().build(new FakeAdapter("openai").thenOk("x"));
        r.gateway.cooldowns().onFailure("k", err(429, LlmFailureKind.RATE_LIMIT));
        assertThat(r.gateway.cooldowns().isCoolingDown("k")).isFalse();
        assertThat(r.gateway.cooldowns().active()).isEmpty();
        assertThat(Duration.ZERO).isNotNull();
    }

    @Test
    void perErrorAllowedFailsOverridesDefault() {
        Rig r = new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getCooldown().setAllowedFails(5);
            p.getRouting().getCooldown().getPerErrorAllowedFails().put("service-unavailable", 0);
        }).build(new FakeAdapter("openai").thenOk("x"));
        Cooldowns c = r.gateway.cooldowns();
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        assertThat(c.isCoolingDown("k")).isTrue();
        c.onFailure("j", err(500, LlmFailureKind.INTERNAL_SERVER));
        assertThat(c.isCoolingDown("j")).isFalse();
    }

    @Test
    void staleEntriesAreEvicted() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        AtomicLong now = new AtomicLong(1000);
        Cooldowns c = r.gateway.cooldowns();
        c.setClock(now::get);
        for (int i = 0; i < 50; i++) {
            c.onFailure("k" + i, err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        }
        assertThat(c.trackedKeys()).isEqualTo(50);
        now.addAndGet(10_000);
        c.onFailure("fresh", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        assertThat(c.trackedKeys()).isEqualTo(1);
    }

    @Test
    void failureRatioCoolsDownEvenWithinAllowedFails() {
        Rig r = new Rig().configure(p -> {
            p.getRouting().getCooldown().setEnabled(true);
            p.getRouting().getCooldown().setAllowedFails(100);
            p.getRouting().getCooldown().setTime(Duration.ofMinutes(5));
        }).build(new FakeAdapter("openai").thenOk("x"));
        Cooldowns c = r.gateway.cooldowns();
        c.setClock(new AtomicLong(1000)::get);
        c.onSuccess("k");
        c.onSuccess("k");
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE));
        assertThat(c.isCoolingDown("k")).isFalse(); // 4 requests < 5
        c.onFailure("k", err(503, LlmFailureKind.SERVICE_UNAVAILABLE)); // 5 requests, 3 failed = 60 %
        assertThat(c.isCoolingDown("k")).isTrue();
        assertThat(c.activeFor("OpenAI")).isEmpty();
        assertThat(c.activeFor("k")).isEmpty();
    }

    @Test
    void unhealthyMarkIsIgnoredOnceTheResultIsStale() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("x");
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("y");
        Rig r = new Rig().configure(p -> p.getRouting().getHealthCheck().setEnabled(true)).build(openai, ollama);
        AtomicLong now = new AtomicLong(1000);
        r.gateway.cooldowns().setClock(now::get);
        HealthChecker hc = new HealthChecker(r.registry, r.gateway.cooldowns(), r.props);
        ollama.available = false;
        hc.runOnce();
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isTrue();
        now.addAndGet(hc.staleAfter().toMillis() - 1);
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isTrue();
        now.addAndGet(2);
        assertThat(r.gateway.cooldowns().isCoolingDown("ollama/llama3.2")).isFalse();
    }
}
