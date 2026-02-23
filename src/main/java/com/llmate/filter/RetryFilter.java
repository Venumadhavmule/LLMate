package com.llmate.filter;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Configures and exposes a Resilience4j {@link Retry} for LLM provider calls.
 *
 * <p>Retries on:
 * <ul>
 *   <li>Rate limit errors (HTTP 429)</li>
 *   <li>Server errors (HTTP 5xx)</li>
 *   <li>Connection timeouts</li>
 * </ul>
 *
 * <p>Does NOT retry on:
 * <ul>
 *   <li>{@link LlmAuthException} — bad API key, retrying won't help</li>
 *   <li>Model-not-found errors — also won't benefit from retry</li>
 * </ul>
 *
 * <p>Configure in application.properties:
 * <pre>
 * llmate.resilience.retry-max-attempts=3
 * llmate.resilience.retry-wait-duration=PT1S
 * </pre>
 */
@Component
public class RetryFilter implements LlmRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RetryFilter.class);

    private final Retry retry;

    public RetryFilter(LlmateProperties props) {
        var r = props.getResilience();

        RetryConfig config = RetryConfig.custom()
            .maxAttempts(r.getRetryMaxAttempts())
            .waitDuration(r.getRetryWaitDuration())
            .retryOnException(ex -> {
                // Don't retry auth errors — they won't self-heal
                if (ex instanceof LlmAuthException) return false;
                // Retry on rate limit and server errors
                if (ex instanceof LlmRateLimitException) return true;
                if (ex instanceof LlmProviderException lpe) return lpe.isRetryable();
                // Retry on connection errors
                return ex instanceof java.net.ConnectException
                    || ex instanceof java.util.concurrent.TimeoutException;
            })
            .build();

        this.retry = Retry.of("llmate-gateway", config);

        this.retry.getEventPublisher()
            .onRetry(event -> log.warn(
                "LLMate ↺ Retry #{} after: {}",
                event.getNumberOfRetryAttempts(),
                event.getLastThrowable() != null
                    ? event.getLastThrowable().getMessage()
                    : "unknown error"))
            .onSuccess(event -> {
                if (event.getNumberOfRetryAttempts() > 0) {
                    log.info("LLMate ✓ Succeeded after {} retries",
                        event.getNumberOfRetryAttempts());
                }
            })
            .onError(event -> log.error(
                "LLMate ✗ Failed after {} retries: {}",
                event.getNumberOfRetryAttempts(),
                event.getLastThrowable() != null
                    ? event.getLastThrowable().getMessage()
                    : "unknown"));
    }

    @Override
    public int order() { return 50; }

    @Override
    public LlmChatRequest preProcess(LlmChatRequest request) {
        return request; // Retry logic is applied at gateway level, not in filter chain
    }

    /** Exposes the configured Retry instance for use in {@link com.llmate.gateway.LlmGateway}. */
    public Retry getRetry() { return retry; }
}
