package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.*;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {

    private static LlmException f(LlmFailureKind k, int status, Duration retryAfter) {
        return new LlmProviderException("p", "m", status, k, retryAfter, null);
    }

    private static final RetryPolicy.Context NO_FB = RetryPolicy.Context.single(false, false, false);

    @Test
    void defaultBudgetIsTwoRetries_andDerivesFromLegacyAttempts() {
        LlmateProperties p = new LlmateProperties();
        assertThat(new RetryPolicy(p).budget("g", LlmFailureKind.INTERNAL_SERVER)).isEqualTo(2);
        p.getResilience().setRetryMaxAttempts(5);
        assertThat(new RetryPolicy(p).budget("g", LlmFailureKind.INTERNAL_SERVER)).isEqualTo(4);
        p.getRouting().getRetry().setNumRetries(1);
        assertThat(new RetryPolicy(p).budget("g", LlmFailureKind.INTERNAL_SERVER)).isEqualTo(1);
    }

    @Test
    void budgetPrecedence_group_then_error_then_default() {
        LlmateProperties p = new LlmateProperties();
        var r = p.getRouting().getRetry();
        r.setNumRetries(2);
        r.getPerError().put("rate-limit", 5);
        r.getPerError().put("default", 1);
        r.getPerGroup().put("fast", java.util.Map.of("rate-limit", 0));
        RetryPolicy rp = new RetryPolicy(p);
        assertThat(rp.budget("other", LlmFailureKind.RATE_LIMIT)).isEqualTo(5);
        assertThat(rp.budget("fast", LlmFailureKind.RATE_LIMIT)).isEqualTo(0);
        assertThat(rp.budget("other", LlmFailureKind.TIMEOUT)).isEqualTo(1);
    }

    @Test
    void contentPolicyReadsTheBadRequestPolicyWhenItHasNoOwn() {
        LlmateProperties p = new LlmateProperties();
        p.getRouting().getRetry().getPerError().put("bad-request", 4);
        assertThat(new RetryPolicy(p).budget("g", LlmFailureKind.CONTENT_POLICY)).isEqualTo(4);
    }

    @Test
    void shouldRetryTable() {
        RetryPolicy rp = new RetryPolicy(new LlmateProperties());
        assertThat(rp.shouldRetry(f(LlmFailureKind.INTERNAL_SERVER, 500, null), NO_FB)).isTrue();
        assertThat(rp.shouldRetry(f(LlmFailureKind.RATE_LIMIT, 429, null), NO_FB)).isTrue();
        assertThat(rp.shouldRetry(f(LlmFailureKind.TIMEOUT, 408, null), NO_FB)).isTrue();
        assertThat(rp.shouldRetry(f(LlmFailureKind.CONNECTION, -1, null), NO_FB)).isTrue();
        assertThat(rp.shouldRetry(f(LlmFailureKind.BAD_REQUEST, 400, null), NO_FB)).isFalse();
        assertThat(rp.shouldRetry(f(LlmFailureKind.NOT_FOUND, 404, null), NO_FB)).isFalse();
        assertThat(rp.shouldRetry(f(LlmFailureKind.UNKNOWN, -1, null), NO_FB)).isFalse();
        // single candidate: retrying a bad key can never help
        assertThat(rp.shouldRetry(new LlmAuthException("x"), NO_FB)).isFalse();
        // context window: no other candidate to move to
        assertThat(rp.shouldRetry(f(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, 400, null), NO_FB)).isFalse();
        // with several healthy candidates and no ctx fallback, another one may take it
        assertThat(rp.shouldRetry(f(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, 400, null),
                new RetryPolicy.Context(2, 2, false, false, false))).isTrue();
        assertThat(rp.shouldRetry(f(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, 400, null),
                new RetryPolicy.Context(2, 2, true, false, false))).isFalse();
        // content policy with a dedicated chain goes to the chain at once
        assertThat(rp.shouldRetry(f(LlmFailureKind.CONTENT_POLICY, 400, null),
                RetryPolicy.Context.single(false, true, false))).isFalse();
    }

    @Test
    void backoffIsExponentialCappedAndJittered() {
        RetryPolicy rp = new RetryPolicy(new LlmateProperties());
        LlmException e = f(LlmFailureKind.INTERNAL_SERVER, 500, null);
        assertThat(rp.backoff(e, 0, () -> 0.0)).isEqualTo(Duration.ofMillis(500));
        assertThat(rp.backoff(e, 1, () -> 0.0)).isEqualTo(Duration.ofMillis(1000));
        assertThat(rp.backoff(e, 2, () -> 0.0)).isEqualTo(Duration.ofMillis(2000));
        assertThat(rp.backoff(e, 10, () -> 0.0)).isEqualTo(Duration.ofMillis(8000));
        assertThat(rp.backoff(e, 0, () -> 1.0)).isEqualTo(Duration.ofMillis(1250)); // + 0.75 s jitter
    }

    @Test
    void retryAfterIsHonouredUpToOneMinute_andFloorApplies() {
        LlmateProperties p = new LlmateProperties();
        RetryPolicy rp = new RetryPolicy(p);
        assertThat(rp.backoff(f(LlmFailureKind.RATE_LIMIT, 429, Duration.ofSeconds(12)), 0, () -> 0.0))
                .isEqualTo(Duration.ofSeconds(12));
        assertThat(rp.backoff(f(LlmFailureKind.RATE_LIMIT, 429, Duration.ofHours(1)), 0, () -> 0.0))
                .isEqualTo(Duration.ofSeconds(60));
        p.getRouting().getRetry().setRetryAfter(Duration.ofSeconds(3));
        assertThat(new RetryPolicy(p).backoff(f(LlmFailureKind.INTERNAL_SERVER, 500, null), 0, () -> 0.0))
                .isEqualTo(Duration.ofSeconds(3));
    }
}
