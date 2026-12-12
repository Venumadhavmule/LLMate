package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/**
 * LiteLLM {@code router-core/tests/call_loop.rs} cases ported to {@code LlmGateway} (round 264): the bad-request
 * fallback, the no-retry failures that still fall back, and the stream retry budget. The Rust host, pre-call checks and
 * Responses-API cases do not apply to LLMate and are not ported.
 */
class CallLoopLiteLlmTablesTest {

    /** call_loop.rs {@code a_bad_request_falls_back_without_retrying}: a 400 is not retried, the fallback serves. */
    @Test
    void aBadRequestFallsBackWithoutRetrying() {
        FakeAdapter primary = new FakeAdapter("openai").thenFail(new LlmProviderException("openai", "bad", 400,
                LlmFailureKind.BAD_REQUEST, null, null));
        FakeAdapter backup = new FakeAdapter("ollama").thenOk("served");
        Rig r = new Rig().configure(p -> {
            p.getRouting().getFallbackChains().put("*", List.of("ollama/x"));
            p.getRouting().getRetry().setNumRetries(3);
        }).build(primary, backup);
        var res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.firstContent()).isEqualTo("served");
        assertThat(primary.calls).hasSize(1);
        assertThat(backup.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    /** call_loop.rs {@code a_failure_no_retry_clears_is_not_retried_but_still_falls_back}: no retry, one fallback hop. */
    @Test
    void aFailureNoRetryClearsIsNotRetriedButStillFallsBack() {
        FakeAdapter primary = new FakeAdapter("openai").thenFail(new LlmAuthException("bad key"));
        FakeAdapter backup = new FakeAdapter("ollama").thenOk("served");
        Rig r = new Rig().configure(p -> {
            p.getRouting().getFallbackChains().put("*", List.of("ollama/x"));
            p.getRouting().getRetry().setNumRetries(3);
        }).build(primary, backup);
        var res = r.gateway.chat(request("openai", "gpt-4o"));
        assertThat(res.firstContent()).isEqualTo("served");
        assertThat(primary.calls).hasSize(1);
        assertThat(r.sleeps).isEmpty();
    }

    /** call_loop.rs {@code a_stream_retry_that_fails_beyond_any_retry_ends_the_retries}: the budget ends the stream retries. */
    @Test
    void aStreamThatFailsOnEveryRetryEndsAtTheBudget() {
        FakeAdapter primary = new FakeAdapter("openai")
                .thenStream(() -> Flux.error(new LlmProviderException("openai", "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null)))
                .thenStream(() -> Flux.error(new LlmProviderException("openai", "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null)))
                .thenStream(() -> Flux.error(new LlmProviderException("openai", "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null)));
        Rig r = new Rig().configure(p -> p.getRouting().getRetry().setNumRetries(2)).build(primary);
        StepVerifier.create(r.gateway.chatStream(request("openai", "gpt-4o")))
                .expectErrorMatches(e -> e instanceof LlmException le
                        && le.failureKind() == LlmFailureKind.INTERNAL_SERVER)
                .verify(java.time.Duration.ofSeconds(10));
        assertThat(primary.calls).hasSize(3); // the first attempt and two retries
    }
}
