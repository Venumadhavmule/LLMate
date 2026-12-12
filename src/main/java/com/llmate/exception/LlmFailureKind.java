package com.llmate.exception;

/**
 * Classification of a failed provider call. Every retry, fallback and (later) cooldown
 * decision reads this value instead of inspecting exception types or message strings.
 *
 * <p>Mirrors LiteLLM's {@code FailureKind} (router-core/src/error.rs).
 */
public enum LlmFailureKind {
    RATE_LIMIT,
    CONTEXT_WINDOW_EXCEEDED,
    CONTENT_POLICY,
    AUTHENTICATION,
    PERMISSION_DENIED,
    NOT_FOUND,
    BAD_REQUEST,
    /** The target cannot serve a parameter of the request (tools, images, response format, reasoning): a 400 raised by the capability check. */
    UNSUPPORTED_PARAMS,
    TIMEOUT,
    CONNECTION,
    INTERNAL_SERVER,
    SERVICE_UNAVAILABLE,
    BAD_GATEWAY,
    UNKNOWN;

    /** Kind implied by an HTTP status alone. */
    public static LlmFailureKind fromStatus(int status) {
        return switch (status) {
            case 400, 413, 422 -> BAD_REQUEST;
            case 401 -> AUTHENTICATION;
            case 403 -> PERMISSION_DENIED;
            case 404 -> NOT_FOUND;
            case 408, 504 -> TIMEOUT;
            case 429 -> RATE_LIMIT;
            case 500 -> INTERNAL_SERVER;
            case 502 -> BAD_GATEWAY;
            case 503, 529 -> SERVICE_UNAVAILABLE;
            default -> status >= 500 ? INTERNAL_SERVER : (status >= 400 ? BAD_REQUEST : UNKNOWN);
        };
    }

    /** True for kinds that are a specialisation of "bad request" (LiteLLM class chain). */
    public boolean isBadRequestFamily() {
        return this == BAD_REQUEST || this == UNSUPPORTED_PARAMS || this == CONTEXT_WINDOW_EXCEEDED || this == CONTENT_POLICY;
    }

    /** Name of the per-error retry key in {@code llmate.routing.retry.per-error.*}. */
    public String configKey() {
        return name().toLowerCase().replace('_', '-');
    }
}
