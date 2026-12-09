package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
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
    void coolingFallbackIsSkippedWhenAHealthyOneExistsAndThePrimaryIsNeverSkipped() {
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
        // the primary itself is cooling but still called (single-candidate protection)
        openai.thenOk("ok");
        r.gateway.cooldowns().onFailure("openai/m", err(429, LlmFailureKind.RATE_LIMIT));
        r.gateway.chat(request("openai", "m"));
        assertThat(openai.calls).hasSize(2);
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
}
