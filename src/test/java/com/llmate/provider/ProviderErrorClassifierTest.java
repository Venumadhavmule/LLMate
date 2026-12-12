package com.llmate.provider;

import com.llmate.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderErrorClassifierTest {

    private static LlmException c(Throwable t) {
        return ProviderErrorClassifier.classify("p", t);
    }

    @Test
    void http5xxIsRetryableAndKeepsStatus_regressionForDefectD1() {
        var ex = HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "bad", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8);
        LlmException r = c(new RuntimeException("wrapped", ex));
        assertThat(r).isInstanceOf(LlmProviderException.class);
        assertThat(r.failureKind()).isEqualTo(LlmFailureKind.BAD_GATEWAY);
        assertThat(r.upstreamStatus()).isEqualTo(502);
        assertThat(((LlmProviderException) r).isRetryable()).isTrue();
    }

    @Test
    void status500And503() {
        assertThat(c(new RuntimeException("HTTP 500 - boom")).failureKind()).isEqualTo(LlmFailureKind.INTERNAL_SERVER);
        assertThat(c(new RuntimeException("503 Service Unavailable")).failureKind()).isEqualTo(LlmFailureKind.SERVICE_UNAVAILABLE);
        assertThat(c(new RuntimeException("HTTP 529 overloaded")).failureKind()).isEqualTo(LlmFailureKind.SERVICE_UNAVAILABLE);
    }

    @Test
    void authAndRateLimitKeepTheirSubclasses() {
        var a = HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "no", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8);
        assertThat(c(a)).isInstanceOf(LlmAuthException.class);
        HttpHeaders h = new HttpHeaders();
        h.add("Retry-After", "7");
        var r = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "slow", h, new byte[0], StandardCharsets.UTF_8);
        LlmException rl = c(r);
        assertThat(rl).isInstanceOf(LlmRateLimitException.class);
        assertThat(rl.retryAfter()).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void forbiddenIsPermissionDeniedNotAuth() {
        var f = HttpClientErrorException.create(HttpStatus.FORBIDDEN, "no", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8);
        assertThat(c(f).failureKind()).isEqualTo(LlmFailureKind.PERMISSION_DENIED);
        assertThat(c(f).getErrorCode().getStatus()).isEqualTo(403);
    }

    @Test
    void contextWindowAndContentPolicyMarkersBeatTheStatus() {
        var cw = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "x", new HttpHeaders(),
                "{\"error\":{\"code\":\"context_length_exceeded\"}}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertThat(c(cw).failureKind()).isEqualTo(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED);
        assertThat(c(cw).getErrorCode()).isEqualTo(LlmErrorCode.LLM_CONTEXT_WINDOW);
        var cp = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "x", new HttpHeaders(),
                "content_policy_violation".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertThat(c(cp).failureKind()).isEqualTo(LlmFailureKind.CONTENT_POLICY);
        assertThat(c(new RuntimeException("HTTP 400 bad")).failureKind()).isEqualTo(LlmFailureKind.BAD_REQUEST);
    }

    @Test
    void connectionAndTimeoutAreClassifiedThroughTheCauseChain_regressionForDefectD2() {
        LlmException conn = c(new RuntimeException("wrap", new ResourceAccessException("io", new ConnectException("refused"))));
        assertThat(conn.failureKind()).isEqualTo(LlmFailureKind.CONNECTION);
        assertThat(((LlmProviderException) conn).isRetryable()).isTrue();
        LlmException to = c(new RuntimeException("wrap", new SocketTimeoutException("read")));
        assertThat(to.failureKind()).isEqualTo(LlmFailureKind.TIMEOUT);
        assertThat(((LlmProviderException) to).isRetryable()).isTrue();
    }

    @Test
    void unknownErrorIsNotRetryable() {
        LlmException u = c(new IllegalStateException("weird"));
        assertThat(u.failureKind()).isEqualTo(LlmFailureKind.UNKNOWN);
        assertThat(((LlmProviderException) u).isRetryable()).isFalse();
    }

    @Test
    void alreadyTypedExceptionsPassThrough() {
        var e = new LlmAuthException("x");
        assertThat(c(e)).isSameAs(e);
    }

    @Test
    void retryAfterAcceptsTheHttpDateForm() {
        var h = new org.springframework.http.HttpHeaders();
        h.set("Retry-After", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(30)));
        java.time.Duration d = ProviderErrorClassifier.parseRetryAfter(h);
        org.assertj.core.api.Assertions.assertThat(d.toSeconds()).isBetween(27L, 30L);
        h.set("Retry-After", "garbage");
        org.assertj.core.api.Assertions.assertThat(ProviderErrorClassifier.parseRetryAfter(h)).isNull();
    }
}
