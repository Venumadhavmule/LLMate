package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;

import java.time.Duration;
import java.util.Map;
import java.util.function.DoubleSupplier;

/**
 * Retry decisions of the router, as pure functions (port of LiteLLM
 * {@code router-core/src/retry.rs}: {@code resolve_retry_policy}, {@code retries_for},
 * {@code should_retry} and the backoff rule).
 *
 * <ul>
 * <li>{@link #budget} – how many retries a failure may use (per group, per error, default).</li>
 * <li>{@link #shouldRetry} – whether the failure is retried at all.</li>
 * <li>{@link #backoff} – how long to wait before the retry.</li>
 * </ul>
 */
@org.springframework.stereotype.Component
public final class RetryPolicy {

    /** What the retry decision knows besides the failure. */
    public record Context(int healthy, int all, boolean hasContextWindowFallbacks,
            boolean hasContentPolicyFallbacks, boolean hasRegularFallbacks) {

        /** The router has one candidate per request until deployments exist. */
        public static Context single(boolean ctxFallbacks, boolean policyFallbacks, boolean regularFallbacks) {
            return new Context(1, 1, ctxFallbacks, policyFallbacks, regularFallbacks);
        }
    }

    private final int defaultRetries;
    private final Map<String, Integer> perError;
    private final Map<String, Map<String, Integer>> perGroup;
    private final Duration floor;
    private final Duration initialDelay;
    private final Duration maxDelay;
    private final Duration jitter;
    private final Duration maxRetryAfter;

    public RetryPolicy(LlmateProperties props) {
        LlmateProperties.RetryConfig c = props.getRouting().getRetry();
        Integer configured = c.getNumRetries();
        this.defaultRetries = Math.max(0, configured != null ? configured
                : props.getResilience().getRetryMaxAttempts() - 1);
        this.perError = c.getPerError();
        this.perGroup = c.getPerGroup();
        this.floor = c.getRetryAfter();
        this.initialDelay = c.getInitialDelay();
        this.maxDelay = c.getMaxDelay();
        this.jitter = c.getJitter();
        this.maxRetryAfter = c.getMaxRetryAfter();
    }

    /** Retries granted to this failure: group policy, else router policy, else the default. */
    public int budget(String group, LlmFailureKind kind) {
        Integer v = lookup(perGroup.get(group), kind);
        if (v == null) {
            v = lookup(perError, kind);
        }
        return v != null ? Math.max(0, v) : defaultRetries;
    }

    /** Most specific key first: the kind itself, then "bad-request" for its subtypes, then "default". */
    private static Integer lookup(Map<String, Integer> policy, LlmFailureKind kind) {
        if (policy == null || policy.isEmpty()) {
            return null;
        }
        Integer v = policy.get(kind.configKey());
        if (v == null && kind.isBadRequestFamily()) {
            v = policy.get(LlmFailureKind.BAD_REQUEST.configKey());
        }
        return v != null ? v : policy.get("default");
    }

    /** Retryable HTTP statuses: 408, 409, 429 and 5xx (LiteLLM {@code should_retry_status}). */
    static boolean retryableStatus(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }

    /** Port of {@code should_retry} in router-core/src/retry.rs. */
    public boolean shouldRetry(LlmException failure, Context ctx) {
        LlmFailureKind kind = failure.failureKind();
        int status = failure.upstreamStatus();

        if (kind == LlmFailureKind.CONTEXT_WINDOW_EXCEEDED) {
            return !ctx.hasContextWindowFallbacks() && ctx.healthy() > 1;
        }
        if (kind == LlmFailureKind.CONTENT_POLICY && ctx.hasContentPolicyFallbacks()) {
            return false;
        }
        Boolean hint = failure.shouldRetryHint();
        if (hint != null && kind != LlmFailureKind.CONTENT_POLICY) {
            // provider's own verdict; still requires a healthy target
            return hint && ctx.healthy() > 0;
        }
        if (status > 0 && !retryableStatus(status) && status != 401 && status != 403) {
            return false;
        }
        if (kind == LlmFailureKind.NOT_FOUND) {
            return false;
        }
        if (kind == LlmFailureKind.RATE_LIMIT && ctx.healthy() == 0 && ctx.hasRegularFallbacks()) {
            return false;
        }
        if ((kind == LlmFailureKind.AUTHENTICATION || kind == LlmFailureKind.PERMISSION_DENIED) && ctx.all() <= 1) {
            return false;
        }
        if (kind == LlmFailureKind.BAD_REQUEST && status < 0) {
            return false;
        }
        if (kind == LlmFailureKind.UNKNOWN && status < 0) {
            return false;
        }
        return ctx.healthy() > 0;
    }

    /**
     * Wait before the {@code attempted}-th retry (0-based count of retries already made).
     * Provider {@code Retry-After} is honoured up to {@code maxRetryAfter}; otherwise
     * {@code initialDelay * 2^attempted} capped at {@code maxDelay}, never below the configured floor.
     * Jitter in [0, jitter) is added; {@code draw} supplies a value in [0, 1).
     */
    public Duration backoff(LlmException failure, int attempted, DoubleSupplier draw) {
        Duration ra = failure.retryAfter();
        double seconds;
        if (ra != null) {
            Duration honoured = ra.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : ra;
            seconds = honoured.toMillis() / 1000.0;
        } else {
            double doubled = initialDelay.toMillis() / 1000.0 * Math.pow(2, Math.min(attempted, 30));
            seconds = Math.min(Math.max(doubled, floor.toMillis() / 1000.0), maxDelay.toMillis() / 1000.0);
        }
        double jit = jitter.toMillis() / 1000.0 * draw.getAsDouble();
        return Duration.ofMillis(Math.round((seconds + jit) * 1000));
    }
}
