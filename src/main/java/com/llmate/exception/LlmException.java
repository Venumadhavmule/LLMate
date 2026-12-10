package com.llmate.exception;

import java.time.Duration;

/**
 * Base exception for all LLMate errors.
 * All provider, routing, and gateway errors extend this class.
 */
public class LlmException extends RuntimeException {

    private final LlmErrorCode errorCode;

    public LlmException(LlmErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode != null ? errorCode : LlmErrorCode.LLM_PROVIDER_ERROR;
    }

    public LlmException(LlmErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode != null ? errorCode : LlmErrorCode.LLM_PROVIDER_ERROR;
    }

    public LlmException(String message) {
        this(LlmErrorCode.LLM_PROVIDER_ERROR, message);
    }

    public LlmException(String message, Throwable cause) {
        this(LlmErrorCode.LLM_PROVIDER_ERROR, message, cause);
    }

    public LlmErrorCode getErrorCode() {
        return errorCode;
    }

    /** Classification used by the retry / fallback decisions. */
    public LlmFailureKind failureKind() {
        return switch (errorCode) {
            case LLM_AUTH_FAILED -> LlmFailureKind.AUTHENTICATION;
            case LLM_PERMISSION_DENIED -> LlmFailureKind.PERMISSION_DENIED;
            case LLM_RATE_LIMIT, LLM_BUDGET_EXCEEDED -> LlmFailureKind.RATE_LIMIT;
            case LLM_BAD_REQUEST -> LlmFailureKind.BAD_REQUEST;
            case LLM_CONTEXT_WINDOW -> LlmFailureKind.CONTEXT_WINDOW_EXCEEDED;
            case LLM_CONTENT_POLICY -> LlmFailureKind.CONTENT_POLICY;
            case LLM_PROVIDER_NOT_FOUND, LLM_NO_DEPLOYMENT -> LlmFailureKind.NOT_FOUND;
            case LLM_TIMEOUT -> LlmFailureKind.TIMEOUT;
            case LLM_UNAVAILABLE -> LlmFailureKind.SERVICE_UNAVAILABLE;
            default -> LlmFailureKind.UNKNOWN;
        };
    }

    private Boolean shouldRetryHint;

    /** Provider {@code x-should-retry} header (true / false), or {@code null} when absent. */
    public Boolean shouldRetryHint() {
        return shouldRetryHint;
    }

    public LlmException withShouldRetryHint(Boolean hint) {
        this.shouldRetryHint = hint;
        return this;
    }

    private String upstreamBody;

    /** Raw error body returned by an OpenAI-wire upstream, or {@code null}; returned as is on the final failure. */
    public String upstreamBody() {
        return upstreamBody;
    }

    public LlmException withUpstreamBody(String body) {
        this.upstreamBody = body;
        return this;
    }

    /** HTTP status reported by the provider, or -1 when unknown. */
    public int upstreamStatus() {
        return -1;
    }

    /** Provider supplied {@code Retry-After}, or {@code null}. */
    public Duration retryAfter() {
        return null;
    }
}
