package com.llmate.exception;

/**
 * Raised when a provider API call fails.
 * Carries the provider ID and HTTP status code for observability.
 */
public class LlmProviderException extends LlmException {

    private final String provider;
    private final int httpStatus;

    public LlmProviderException(String provider, String message, int httpStatus) {
        super("[" + provider + "] " + message);
        this.provider   = provider;
        this.httpStatus = httpStatus;
    }

    public LlmProviderException(String provider, String message, Throwable cause) {
        super("[" + provider + "] " + message, cause);
        this.provider   = provider;
        this.httpStatus = -1;
    }

    public String getProvider()  { return provider; }
    public int getHttpStatus()   { return httpStatus; }

    public boolean isRetryable() {
        return httpStatus == 429 || httpStatus >= 500;
    }
}
