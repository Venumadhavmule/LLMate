package com.llmate.advice;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.exception.LlmRateLimitException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A rate-limit refusal tells the client when to retry: the Retry-After header of the 429. */
class RateLimitRetryAfterTest {

    @Test
    void retryAfterBecomesTheHeaderInSeconds() {
        var res = new GlobalExceptionHandler().handleLlmException(
                new LlmRateLimitException("limit", Duration.ofMillis(12_400), null));
        assertThat(res.getStatusCode().value()).isEqualTo(429);
        assertThat(res.getHeaders().getFirst("Retry-After")).isEqualTo("13"); // rounded up
    }

    @Test
    void noRetryAfterNoHeader() {
        var res = new GlobalExceptionHandler().handleLlmException(new LlmRateLimitException("limit"));
        assertThat(res.getHeaders().getFirst("Retry-After")).isNull();
    }

    @Test
    void theHeaderIsAtLeastOneSecond() {
        var res = new GlobalExceptionHandler().handleLlmException(
                new LlmRateLimitException("limit", Duration.ofMillis(5), null));
        assertThat(res.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }
}
