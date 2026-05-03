package com.llmate.exception;

/** Raised when a provider limits the rate of requests. */
public class LlmRateLimitException extends LlmException {
    public LlmRateLimitException(String message) {
        super(LlmErrorCode.LLM_RATE_LIMIT, message);
    }

    public LlmRateLimitException(String message, Throwable cause) {
        super(LlmErrorCode.LLM_RATE_LIMIT, message, cause);
    }
}
