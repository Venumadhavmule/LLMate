package com.llmate.exception;

import java.time.Duration;

/** Raised when a provider limits the rate of requests. */
public class LlmRateLimitException extends LlmException {

    private final Duration retryAfter;

    public LlmRateLimitException(String message) {
        super(LlmErrorCode.LLM_RATE_LIMIT, message);
        this.retryAfter = null;
    }

    public LlmRateLimitException(String message, Throwable cause) {
        super(LlmErrorCode.LLM_RATE_LIMIT, message, cause);
        this.retryAfter = null;
    }

    public LlmRateLimitException(String message, Duration retryAfter, Throwable cause) {
        super(LlmErrorCode.LLM_RATE_LIMIT, message, cause);
        this.retryAfter = retryAfter;
    }

    @Override
    public LlmFailureKind failureKind() {
        return LlmFailureKind.RATE_LIMIT;
    }

    @Override
    public int upstreamStatus() {
        return 429;
    }

    @Override
    public Duration retryAfter() {
        return retryAfter;
    }
}
