package com.llmate.exception;

import java.time.Duration;

/** Raised when an upstream provider returns an error or cannot be reached. */
public class LlmProviderException extends LlmException {

    private final String provider;
    private final int httpStatus;
    private final LlmFailureKind kind;
    private final Duration retryAfter;

    public LlmProviderException(String provider, String message, int httpStatus) {
        this(provider, message, httpStatus, LlmFailureKind.fromStatus(httpStatus), null, null);
    }

    public LlmProviderException(String provider, String message, Throwable cause) {
        this(provider, message, -1, LlmFailureKind.UNKNOWN, null, cause);
    }

    public LlmProviderException(String provider, String message, int httpStatus,
            LlmFailureKind kind, Duration retryAfter, Throwable cause) {
        super(resolveErrorCode(kind), "[" + provider + "] " + message, cause);
        this.provider = provider;
        this.httpStatus = httpStatus;
        this.kind = kind != null ? kind : LlmFailureKind.UNKNOWN;
        this.retryAfter = retryAfter;
    }

    private static LlmErrorCode resolveErrorCode(LlmFailureKind kind) {
        if (kind == null) {
            return LlmErrorCode.LLM_PROVIDER_ERROR;
        }
        return switch (kind) {
            case BAD_REQUEST, UNSUPPORTED_PARAMS -> LlmErrorCode.LLM_BAD_REQUEST;
            case CONTEXT_WINDOW_EXCEEDED -> LlmErrorCode.LLM_CONTEXT_WINDOW;
            case CONTENT_POLICY -> LlmErrorCode.LLM_CONTENT_POLICY;
            case AUTHENTICATION -> LlmErrorCode.LLM_AUTH_FAILED;
            case PERMISSION_DENIED -> LlmErrorCode.LLM_PERMISSION_DENIED;
            case NOT_FOUND -> LlmErrorCode.LLM_PROVIDER_NOT_FOUND;
            case RATE_LIMIT -> LlmErrorCode.LLM_RATE_LIMIT;
            case TIMEOUT -> LlmErrorCode.LLM_TIMEOUT;
            case SERVICE_UNAVAILABLE -> LlmErrorCode.LLM_UNAVAILABLE;
            default -> LlmErrorCode.LLM_PROVIDER_ERROR;
        };
    }

    public String getProvider() {
        return provider;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    @Override
    public LlmFailureKind failureKind() {
        return kind;
    }

    @Override
    public int upstreamStatus() {
        return httpStatus;
    }

    @Override
    public Duration retryAfter() {
        return retryAfter;
    }

    /** Transient failures worth retrying: rate limit, timeouts, connection and 5xx. */
    public boolean isRetryable() {
        return switch (kind) {
            case RATE_LIMIT, TIMEOUT, CONNECTION, INTERNAL_SERVER, SERVICE_UNAVAILABLE, BAD_GATEWAY -> true;
            default -> httpStatus == 429 || httpStatus >= 500;
        };
    }
}
