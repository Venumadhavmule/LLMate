package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.*;
import com.llmate.gateway.LlmGateway;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmStreamChunk;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Retry, failover and streaming behaviour of {@code LlmGateway}, with scripted fake adapters. */
class LlmGatewayCallLoopTest {

    private static LlmProviderExceptionFactory err = new LlmProviderExceptionFactory();

    static final class LlmProviderExceptionFactory {
        LlmException server() {
            return new LlmProviderException("x", "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null);
        }
        LlmException rateLimit(Duration ra) {
            return new LlmRateLimitException("slow", ra, null);
        }
        LlmException ctx() {
            return new LlmProviderException("x", "too long", 400, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, null, null);
        }
        LlmException policy() {
            return new LlmProviderException("x", "no", 400, LlmFailureKind.CONTENT_POLICY, null, null);
        }
    }

    private static Rig rig(FakeAdapter... a) {
        return new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
        }).build(a);
    }

    // ── retries ───────────────────────────────────────────

    @Test
    void perRequestNumRetriesOverridesThePolicy() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server());
        Rig r = rig(openai);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("num_retries", 0)).build();
        assertThatThrownBy(() -> r.gateway.chat(req)).isInstanceOf(LlmException.class);
        assertThat(openai.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    @Test
    void perRequestTimeoutIsATypedRetryableTimeout() {
        FakeAdapter openai = new FakeAdapter("openai").then(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        Rig r = rig(openai);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("timeout", 0.1, "num_retries", 1)).build();
        assertThatThrownBy(() -> r.gateway.chat(req)).isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).failureKind()).isEqualTo(LlmFailureKind.TIMEOUT));
        assertThat(openai.calls).hasSize(2); // one retry
    }

    @Test
    void timeoutOptionAcceptsStringsAndIgnoresGarbage() {
        LlmChatRequest ok = LlmChatRequest.builder().userMessage("x").providerOptions(Map.of("timeout", "2.5")).build();
        LlmChatRequest bad = LlmChatRequest.builder().userMessage("x").providerOptions(Map.of("timeout", "abc")).build();
        assertThat(LlmGateway.timeoutOverride(ok)).isEqualTo(Duration.ofMillis(2500));
        assertThat(LlmGateway.timeoutOverride(bad)).isNull();
    }

    @Test
    void streamTimeoutBoundsTheFirstChunkAndFallsBackToRetry() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.<LlmStreamChunk>never())
                .thenStream(() -> Flux.just(LlmStreamChunk.token("s", "openai", "m", "ok")));
        Rig r = rig(a);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("stream_timeout", 0.1, "num_retries", 1)).build();
        List<LlmStreamChunk> chunks = r.gateway.chatStream(req).collectList().block(Duration.ofSeconds(5));
        assertThat(a.calls).hasSize(2);
        assertThat(chunks).isNotEmpty();
    }

    @Test
    void streamIdleTimeoutCutsAStreamThatGoesSilentAfterContent() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.concat(
                Flux.just(LlmStreamChunk.token("s", "openai", "m", "partial")), Flux.<LlmStreamChunk>never()));
        Rig r = rig(a);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi")
                .providerOptions(Map.of("stream_idle_timeout", 0.1)).build();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> r.gateway.chatStream(req).collectList().block(Duration.ofSeconds(5)))
                .hasMessageContaining("No stream chunk for");
        assertThat(LlmGateway.streamIdleTimeoutOverride(req)).isEqualTo(Duration.ofMillis(100));
    }

    @Test
    void streamTimeoutRecordsAPenaltyLatencySample() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.<LlmStreamChunk>never());
        Rig r = new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getRouting().setStreamTimeout(Duration.ofMillis(100));
            p.getRouting().getRetry().setNumRetries(0);
            p.getRouting().getStrategyArgs().put("timeout-penalty-ms", 30000.0);
        }).build(a);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").build();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> r.gateway.chatStream(req).collectList().block(Duration.ofSeconds(5)));
        assertThat(r.router.deployments().stats().latency("openai/gpt-4o")).isEqualTo(30000.0);
    }

    @Test
    void routerDefaultStreamIdleTimeoutCutsASilentStream() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.concat(
                Flux.just(LlmStreamChunk.token("s", "openai", "m", "partial")), Flux.<LlmStreamChunk>never()));
        Rig r = new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getRouting().setStreamIdleTimeout(Duration.ofMillis(100));
        }).build(a);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").build();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> r.gateway.chatStream(req).collectList().block(Duration.ofSeconds(5)))
                .hasMessageContaining("No stream chunk for");
    }

    @Test
    void aTimedOutStreamCancelsItsUpstreamSubscription() {
        java.util.concurrent.atomic.AtomicInteger cancelled = new java.util.concurrent.atomic.AtomicInteger();
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.concat(
                Flux.just(LlmStreamChunk.token("s", "openai", "m", "partial")), Flux.<LlmStreamChunk>never())
                .doOnCancel(cancelled::incrementAndGet));
        Rig r = new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getRouting().setStreamIdleTimeout(Duration.ofMillis(100));
            p.getRouting().getRetry().setNumRetries(0);
        }).build(a);
        LlmChatRequest req = LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").build();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> r.gateway.chatStream(req).collectList().block(Duration.ofSeconds(5)));
        assertThat(cancelled.get()).as("the HTTP exchange behind the Flux is released").isEqualTo(1);
    }

    @Test
    void streamTimeoutOptionFallsBackToTimeout() {
        LlmChatRequest t = LlmChatRequest.builder().userMessage("x").providerOptions(Map.of("timeout", 3)).build();
        LlmChatRequest s = LlmChatRequest.builder().userMessage("x")
                .providerOptions(Map.of("timeout", 3, "stream_timeout", 1)).build();
        assertThat(LlmGateway.streamTimeoutOverride(t)).isEqualTo(Duration.ofSeconds(3));
        assertThat(LlmGateway.streamTimeoutOverride(s)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void defaultModelTableComesFromProperties() {
        Rig r = rig(new FakeAdapter("openai").thenOk("x"));
        assertThat(r.router.defaultModelFor("openai")).contains("gpt-4o-mini");
        assertThat(r.router.defaultModelFor("nope")).isEmpty();
    }

    @Test
    void transientFailureIsRetriedOnTheSameTargetThenSucceeds() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server()).thenFail(err.server()).thenOk("done");
        Rig r = rig(openai);
        LlmChatResponse res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.firstContent()).isEqualTo("done");
        assertThat(openai.calls).hasSize(3);
        assertThat(res.getRetries()).isEqualTo(2);
        assertThat(res.getFallbackDepth()).isZero();
        assertThat(res.getServedBy()).isEqualTo("openai/gpt-4o");
        // jitter draw is 0: 0.5 s then 1 s
        assertThat(r.sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000));
    }

    @Test
    void retryAfterIsUsedAsTheWait() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.rateLimit(Duration.ofSeconds(9))).thenOk("ok");
        Rig r = rig(openai);
        r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(r.sleeps).containsExactly(Duration.ofSeconds(9));
    }

    @Test
    void retryBudgetIsExhaustedThenTheTypedErrorSurfaces() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server());
        Rig r = rig(openai);
        assertThatThrownBy(() -> r.gateway.chat(request("openai", "gpt-4o")))
                .isInstanceOfSatisfying(LlmException.class,
                        e -> assertThat(e.failureKind()).isEqualTo(LlmFailureKind.INTERNAL_SERVER));
        assertThat(openai.calls).hasSize(3); // 1 + default 2 retries
    }

    @Test
    void authErrorsAndBadRequestsAreNeverRetried() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(new LlmAuthException("bad key"));
        Rig r = rig(a);
        assertThatThrownBy(() -> r.gateway.chat(request("openai", "gpt-4o"))).isInstanceOf(LlmAuthException.class);
        assertThat(a.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    @Test
    void perErrorPolicyOverridesTheDefaultBudget() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(err.rateLimit(null));
        Rig r = rig(a);
        r.props.getRouting().getRetry().getPerError().put("rate-limit", 4);
        r = r.build(a);
        Rig fin = r;
        assertThatThrownBy(() -> fin.gateway.chat(request("openai", "gpt-4o"))).isInstanceOf(LlmRateLimitException.class);
        assertThat(a.calls).hasSize(5);
    }

    @Test
    void rawInfrastructureExceptionsAreClassifiedAndRetried_regressionForDefectD2() {
        FakeAdapter a = new FakeAdapter("openai")
                .then(() -> { throw new RuntimeException("wrap", new java.net.ConnectException("refused")); })
                .thenOk("back");
        Rig r = rig(a);
        assertThat(r.gateway.chat(request("openai", "gpt-4o")).firstContent()).isEqualTo("back");
        assertThat(a.calls).hasSize(2);
    }

    @Test
    void callerErrorsAreNotTouched() {
        FakeAdapter a = new FakeAdapter("openai").then(() -> { throw new IllegalArgumentException("bad input"); });
        Rig r = rig(a);
        assertThatThrownBy(() -> r.gateway.chat(request("openai", "gpt-4o")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(a.calls).hasSize(1);
    }

    // ── fallbacks, blocking ───────────────────────────────

    @Test
    void fallbackOverridesApplyOnlyToTheFallbackHop() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("from ollama");
        Rig r = rig(openai, ollama);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/llama3.2"));
        var o = new com.llmate.config.LlmateProperties.FallbackOverride();
        o.setTemperature(0.0);
        o.setMaxTokens(100);
        r.props.getRouting().getFallbackOverrides().put("ollama/llama3.2", o);
        r = r.build(openai, ollama);
        r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(openai.calls.get(0).getTemperature()).isEqualTo(0.7);
        assertThat(ollama.calls.get(0).getTemperature()).isEqualTo(0.0);
        assertThat(ollama.calls.get(0).getMaxTokens()).isEqualTo(100);
    }

    @Test
    void blockingChatFailsOverAfterRetriesAreSpent() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("from ollama");
        Rig r = rig(openai, ollama);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/llama3.2"));
        r = r.build(openai, ollama);
        LlmChatResponse res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.firstContent()).isEqualTo("from ollama");
        assertThat(res.getServedBy()).isEqualTo("ollama/llama3.2");
        assertThat(res.getFallbackDepth()).isEqualTo(1);
        assertThat(openai.calls).hasSize(3);
        assertThat(ollama.calls).hasSize(1);
        assertThat(res.getRetries()).isEqualTo(2);
    }

    @Test
    void theFailedTargetIsNeverUsedAsItsOwnFallback_regressionForDefectD5() {
        FakeAdapter openai = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter ollama = new FakeAdapter("ollama").thenOk("ok");
        Rig r = rig(openai, ollama);
        r.props.getRouting().setFallbacks(List.of("openai/gpt-4o", "ollama/llama3.2"));
        r = r.build(openai, ollama);
        LlmChatResponse res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.getServedBy()).isEqualTo("ollama/llama3.2");
        assertThat(openai.calls).hasSize(3); // not retried a 4th time as a "fallback"
    }

    @Test
    void walksTheChainAndRaisesTheOriginalErrorWhenEverythingFails() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter b = new FakeAdapter("ollama").thenFail(new LlmProviderException("o", "down", 503));
        Rig r = rig(a, b);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/x"));
        r.props.getRouting().getRetry().setNumRetries(0);
        r = r.build(a, b);
        Rig fin = r;
        assertThatThrownBy(() -> fin.gateway.chat(request("openai", "gpt-4o")))
                .isInstanceOfSatisfying(LlmException.class, e -> {
                    assertThat(e.failureKind()).isEqualTo(LlmFailureKind.INTERNAL_SERVER); // the level's own error
                    assertThat(e.getSuppressed()).hasSize(1);
                });
    }

    @Test
    void maxFallbacksBoundsTheWalk() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter b = new FakeAdapter("b").thenFail(err.server());
        FakeAdapter c = new FakeAdapter("c").thenOk("ok");
        Rig r = rig(a, b, c);
        r.props.getRouting().getRetry().setNumRetries(0);
        r.props.getRouting().setMaxFallbacks(1);
        r.props.getRouting().getFallbackChains().put("*", List.of("b/m", "c/m"));
        r = r.build(a, b, c);
        Rig fin = r;
        assertThatThrownBy(() -> fin.gateway.chat(request("openai", "gpt-4o"))).isInstanceOf(LlmException.class);
        assertThat(c.calls).isEmpty();
    }

    @Test
    void contextWindowOverflowUsesOnlyItsOwnChain_andSkipsRetries() {
        FakeAdapter small = new FakeAdapter("openai").thenFail(err.ctx());
        FakeAdapter big = new FakeAdapter("anthropic").thenOk("long ctx");
        Rig r = rig(small, big);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/should-not-be-used"));
        r.props.getRouting().getContextWindowFallbacks().put("gpt-4o", List.of("anthropic/claude"));
        r = r.build(small, big);
        LlmChatResponse res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.getServedBy()).isEqualTo("anthropic/claude");
        assertThat(small.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    @Test
    void contextWindowWithoutItsChainDoesNotFallBackToTheRegularOne() {
        FakeAdapter small = new FakeAdapter("openai").thenFail(err.ctx());
        FakeAdapter other = new FakeAdapter("ollama").thenOk("x");
        Rig r = rig(small, other);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/llama3.2"));
        r = r.build(small, other);
        Rig fin = r;
        assertThatThrownBy(() -> fin.gateway.chat(request("openai", "gpt-4o")))
                .isInstanceOfSatisfying(LlmException.class,
                        e -> assertThat(e.failureKind()).isEqualTo(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED));
        assertThat(other.calls).isEmpty();
    }

    @Test
    void contentPolicyUsesItsOwnChain() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(err.policy());
        FakeAdapter b = new FakeAdapter("mistral").thenOk("permissive");
        Rig r = rig(a, b);
        r.props.getRouting().getContentPolicyFallbacks().put("*", List.of("mistral/large"));
        r = r.build(a, b);
        assertThat(r.gateway.chat(request("openai", "gpt-4o")).getServedBy()).isEqualTo("mistral/large");
    }

    @Test
    void fallbackTargetsMayBeAliases() {
        FakeAdapter a = new FakeAdapter("openai").thenFail(err.server());
        FakeAdapter b = new FakeAdapter("ollama").thenOk("ok");
        Rig r = rig(a, b);
        r.props.getRouting().getRetry().setNumRetries(0);
        r.props.getRouting().getAliases().put("local", "ollama/llama3.2");
        r.props.getRouting().getFallbackChains().put("gpt-4o", List.of("local"));
        r = r.build(a, b);
        assertThat(r.gateway.chat(request("openai", "gpt-4o")).getServedBy()).isEqualTo("ollama/llama3.2");
    }

    // ── mock failures (test hook) ─────────────────────────

    @Test
    void mockFailureIsIgnoredUnlessEnabled() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("fine");
        Rig r = rig(a);
        LlmChatRequest req = request("openai", "gpt-4o");
        req.setProviderOptions(Map.of("mock_failure", "server_error"));
        assertThat(r.gateway.chat(req).firstContent()).isEqualTo("fine");
        assertThat(r.sleeps).isEmpty();
    }

    @Test
    void mockFailureExercisesRetryWithoutCallingTheProvider() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("fine");
        Rig r = rig(a);
        r.props.getTesting().setMocksEnabled(true);
        LlmChatRequest req = request("openai", "gpt-4o");
        req.setProviderOptions(Map.of("mock_failure", "server_error", "mock_failure_count", 2));
        LlmChatResponse res = r.gateway.chat(req);
        assertThat(res.getRetries()).isEqualTo(2);
        assertThat(a.calls).hasSize(1); // only the 3rd attempt reached the provider
    }

    @Test
    void mockFailureExercisesFallback() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("unused");
        FakeAdapter b = new FakeAdapter("ollama").thenOk("fb");
        Rig r = rig(a, b);
        r.props.getTesting().setMocksEnabled(true);
        r.props.getRouting().getRetry().setNumRetries(0);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/l"));
        r = r.build(a, b);
        LlmChatRequest req = request("openai", "gpt-4o");
        req.setProviderOptions(Map.of("mock_failure", "rate_limit"));
        assertThat(r.gateway.chat(req).getServedBy()).isEqualTo("ollama/l");
        assertThat(a.calls).isEmpty();
    }

    // ── streaming ─────────────────────────────────────────

    @Test
    void streamFailingBeforeContentRetriesThenFallsOver() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.error(err.server()));
        FakeAdapter b = new FakeAdapter("ollama").thenStream(() -> tokens("ollama", "he", "llo"));
        Rig r = rig(a, b);
        r.props.getRouting().getRetry().setNumRetries(1);
        r.props.getRouting().getRetry().setInitialDelay(Duration.ofMillis(1));
        r.props.getRouting().getRetry().setJitter(Duration.ZERO);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/l"));
        r = r.build(a, b);
        List<LlmStreamChunk> chunks = r.gateway.chatStream(request("openai", "gpt-4o")).collectList().block(Duration.ofSeconds(5));
        assertThat(a.calls).hasSize(2); // 1 + 1 retry
        assertThat(chunks.get(0).getProviderOptions()).containsKey("fallback_notice");
        String text = chunks.stream().filter(c -> !c.isFinished()).map(LlmStreamChunk::getDeltaContent).reduce("", String::concat);
        assertThat(text).isEqualTo("hello");
    }

    @Test
    void streamNeverRepeatsTheFailedProvider_regressionForDefectD5() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() -> Flux.error(err.server()));
        FakeAdapter b = new FakeAdapter("ollama").thenStream(() -> tokens("ollama", "ok"));
        Rig r = rig(a, b);
        r.props.getRouting().getRetry().setNumRetries(0);
        r.props.getRouting().setFallbacks(List.of("openai/gpt-4o", "ollama/l"));
        r = r.build(a, b);
        r.gateway.chatStream(request("openai", "gpt-4o")).collectList().block(Duration.ofSeconds(5));
        assertThat(a.calls).hasSize(1);
        assertThat(b.calls).hasSize(1);
    }

    @Test
    void streamFailingAfterContentIsNotRestartedByDefault() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() ->
                Flux.concat(Flux.just(LlmStreamChunk.token("s", "openai", "m", "par")), Flux.error(err.server())));
        FakeAdapter b = new FakeAdapter("ollama").thenStream(() -> tokens("ollama", "ok"));
        Rig r = rig(a, b);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/l"));
        r = r.build(a, b);
        StepVerifier.create(r.gateway.chatStream(request("openai", "gpt-4o")))
                .expectNextCount(1)
                .expectError(LlmException.class)
                .verify(Duration.ofSeconds(5));
        assertThat(b.calls).isEmpty();
    }

    @Test
    void midStreamFallbackContinuesWithThePartialTextAsAssistantPrefix() {
        FakeAdapter a = new FakeAdapter("openai").thenStream(() ->
                Flux.concat(Flux.just(LlmStreamChunk.token("s", "openai", "m", "par")), Flux.error(err.server())));
        FakeAdapter b = new FakeAdapter("ollama").thenStream(() -> tokens("ollama", "tial"));
        Rig r = rig(a, b);
        r.props.getRouting().setMidStreamFallback(true);
        r.props.getRouting().getFallbackChains().put("*", List.of("ollama/l"));
        r = r.build(a, b);
        r.gateway.chatStream(request("openai", "gpt-4o")).collectList().block(Duration.ofSeconds(5));
        var msgs = b.calls.get(0).getMessages();
        assertThat(msgs.get(msgs.size() - 1).getContent()).isEqualTo("par");
        assertThat(msgs.get(msgs.size() - 1).getRole().name()).isEqualTo("ASSISTANT");
    }

    @Test
    void midStreamFallbackSkipsASiblingThatCannotTakeAnAssistantPrefix() {
        // group g: g-1 fails after content, g-2 refuses an assistant prefix, g-3 takes it
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getRetry().setNumRetries(0);
        props.getRouting().setMidStreamFallback(true);
        var a = new LlmateProperties.ModelEntry();
        a.setName("g"); a.setModel("m-a"); a.setBaseUrl("http://x");
        var b = new LlmateProperties.ModelEntry();
        b.setName("g"); b.setModel("m-b"); b.setBaseUrl("http://x");
        b.setSupportsAssistantPrefill(false);
        var c = new LlmateProperties.ModelEntry();
        c.setName("g"); c.setModel("m-c"); c.setBaseUrl("http://x");
        props.setModelList(new java.util.ArrayList<>(List.of(a, b, c)));
        Map<String, FakeAdapter> made = new java.util.HashMap<>();
        var factory = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(com.llmate.routing.Deployment d) {
                return made.computeIfAbsent(d.id(), FakeAdapter::new);
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var deployments = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        var router = new LlmRouter(registry, props, deployments);
        made.get("g-1").thenStream(() -> Flux.concat(
                Flux.just(LlmStreamChunk.token("s", "g-1", "m", "par")), Flux.error(err.server())));
        made.get("g-3").thenStream(() -> tokens("g-3", "tial"));
        var gateway = new LlmGateway(router, registry, List.<com.llmate.filter.LlmRequestFilter>of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props), RoutingMetrics.none(),
                d -> { }, () -> 0.0);
        gateway.chatStream(request(null, "g")).collectList().block(Duration.ofSeconds(5));
        assertThat(made.get("g-2").calls).isEmpty();
        var msgs = made.get("g-3").calls.get(0).getMessages();
        assertThat(msgs.get(msgs.size() - 1).getContent()).isEqualTo("par");
    }

    @Test
    void chatFailoverSkipsASiblingThatDoesNotServeChat() {
        // group g: g-1 fails, g-2 serves only embeddings, g-3 serves chat: the chat failover must land on g-3
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getRetry().setNumRetries(0);
        var a = new LlmateProperties.ModelEntry();
        a.setName("g"); a.setModel("m-a"); a.setBaseUrl("http://x");
        var b = new LlmateProperties.ModelEntry();
        b.setName("g"); b.setModel("m-b"); b.setBaseUrl("http://x");
        b.setSupportedEndpoints(new java.util.LinkedHashSet<>(List.of("embeddings")));
        var c = new LlmateProperties.ModelEntry();
        c.setName("g"); c.setModel("m-c"); c.setBaseUrl("http://x");
        props.setModelList(new java.util.ArrayList<>(List.of(a, b, c)));
        Map<String, FakeAdapter> made = new java.util.HashMap<>();
        var factory = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(com.llmate.routing.Deployment d) {
                return made.computeIfAbsent(d.id(), FakeAdapter::new);
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var deployments = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        var router = new LlmRouter(registry, props, deployments);
        made.get("g-1").thenFail(err.server());
        made.get("g-3").thenOk("from c");
        var gateway = new LlmGateway(router, registry, List.<com.llmate.filter.LlmRequestFilter>of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props), RoutingMetrics.none(),
                d -> { }, () -> 0.0);
        LlmChatResponse res = gateway.chat(request(null, "g"));
        assertThat(res.firstContent()).isEqualTo("from c");
        assertThat(made.get("g-2").calls).isEmpty();
    }

    @Test
    void everyOrderTierOfTheGroupIsTriedBeforeTheCrossGroupChain() {
        // g-1 and g-2 are tier 1, g-3 is tier 2 and serves; the chain target ollama must not be touched
        LlmateProperties props = new LlmateProperties();
        props.getRouting().getRetry().setNumRetries(0);
        var a = new LlmateProperties.ModelEntry();
        a.setName("g"); a.setModel("m-a"); a.setBaseUrl("http://x"); a.setOrder(1);
        var b = new LlmateProperties.ModelEntry();
        b.setName("g"); b.setModel("m-b"); b.setBaseUrl("http://x"); b.setOrder(1);
        var c = new LlmateProperties.ModelEntry();
        c.setName("g"); c.setModel("m-c"); c.setBaseUrl("http://x"); c.setOrder(2);
        props.setModelList(new java.util.ArrayList<>(List.of(a, b, c)));
        props.getRouting().getFallbackChains().put("*", List.of("ollama/llama3.2"));
        Map<String, FakeAdapter> made = new java.util.HashMap<>();
        var factory = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(com.llmate.routing.Deployment d) {
                return made.computeIfAbsent(d.id(), FakeAdapter::new);
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var deployments = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        var router = new LlmRouter(registry, props, deployments);
        made.get("g-1").thenFail(err.server());
        made.get("g-2").thenFail(err.server());
        made.get("g-3").thenOk("from tier 2");
        var gateway = new LlmGateway(router, registry, List.<com.llmate.filter.LlmRequestFilter>of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props), RoutingMetrics.none(),
                d -> { }, () -> 0.0);
        LlmChatResponse res = gateway.chat(request(null, "g"));
        assertThat(res.firstContent()).isEqualTo("from tier 2");
        assertThat(res.getServedBy()).isEqualTo("g-3/m-c");
        assertThat(made.get("g-2").calls).hasSize(1);
        assertThat(res.getFallbackDepth()).isEqualTo(2);
    }
}
