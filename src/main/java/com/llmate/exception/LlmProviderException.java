package com.llmate.exception;

/**
 * Raised when a provider API call fails.
 * Carries the provider ID and HTTP status code for observability.
 */
public class LlmProviderException extends LlmException {

    private final String provider;
    private final int httpStatus;

    public LlmProviderException(String provider, String message, int httpStatus) {
        super(resolveErrorCode(httpStatus), "[" + provider + "] " + message);
        this.provider = provider;
        this.httpStatus = httpStatus;
    }

    public LlmProviderException(String provider, String message, Throwable cause) {
        super(LlmErrorCode.LLM_PROVIDER_ERROR, "[" + provider + "] " + message, cause);
        this.provider = provider;
        this.httpStatus = -1;
    }

    private static LlmErrorCode resolveErrorCode(int httpStatus) {
        return switch (httpStatus) {
            case 400 -> LlmErrorCode.LLM_BAD_REQUEST;
            case 401, 403 -> LlmErrorCode.LLM_AUTH_FAILED;
            case 404 -> LlmErrorCode.LLM_PROVIDER_NOT_FOUND;
            case 429 -> LlmErrorCode.LLM_RATE_LIMIT;
            default -> LlmErrorCode.LLM_PROVIDER_ERROR;
        };
    }

    public String getProvider() {
        return provider;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public boolean isRetryable() {
        return httpStatus == 429 || httpStatus >= 500;
    }
}
