package com.llmate.filter;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;

/**
 * Interceptor for cross-cutting concerns in the LLM request lifecycle.
 *
 * <p>Register by annotating your implementation with {@code @Component}.
 * Filters run in {@link #order()} sequence — lower values execute first.
 *
 * <p>Built-in filters (in execution order):
 * <ol>
 *   <li>order=5   — {@link AuditLoggingFilter}  (MDC + structured logging)</li>
 *   <li>order=10  — {@link MetricsFilter}        (Micrometer metrics)</li>
 *   <li>order=50  — (free; retries are now owned by the router call loop)</li>
 * </ol>
 *
 * <p>To add a custom filter:
 * <pre>
 * {@literal @}Component
 * public class RateLimitFilter implements LlmRequestFilter {
 *     {@literal @}Override public int order() { return 20; }
 *
 *     {@literal @}Override
 *     public LlmChatRequest preProcess(LlmChatRequest request) {
 *         // check rate limit, add headers, modify request...
 *         return request;
 *     }
 * }
 * </pre>
 */
public interface LlmRequestFilter extends Comparable<LlmRequestFilter> {

    /**
     * Called before the provider adapter is invoked.
     * Can inspect or modify the request. Return the (possibly modified) request.
     */
    default LlmChatRequest preProcess(LlmChatRequest request) {
        return request;
    }

    /**
     * Called after a successful provider response.
     * Can inspect, log, or modify the response. Return the (possibly modified) response.
     *
     * @param request    the final routed request (provider+model resolved)
     * @param response   the provider's response
     * @param durationMs wall-clock time from request to response
     */
    default LlmChatResponse postProcess(LlmChatRequest request,
                                        LlmChatResponse response,
                                        long durationMs) {
        return response;
    }

    /**
     * Called when the provider throws any exception.
     * Use for error logging, metrics, alerts.
     */
    default void onError(LlmChatRequest request, Exception ex, long durationMs) {}

    /**
     * Execution order. Lower runs first.
     * Suggested ranges:
     *   1–9   authentication / tenant resolution
     *   10–19 logging / tracing
     *   20–39 rate limiting / quotas
     *   40–59 resilience (retry, circuit breaker)
     *   60–99 transformation / enrichment
     */
    default int order() { return 100; }

    @Override
    default int compareTo(LlmRequestFilter other) {
        return Integer.compare(this.order(), other.order());
    }
}
