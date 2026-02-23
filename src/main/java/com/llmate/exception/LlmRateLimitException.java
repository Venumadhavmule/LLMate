package com.llmate.exception;

/** Provider returned HTTP 429 — rate limit or quota exhausted. */
public class LlmRateLimitException extends LlmProviderException {
    public LlmRateLimitException(String provider, String message) {
        super(provider, message, 429);
    }
}
