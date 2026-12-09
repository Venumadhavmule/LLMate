package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Micrometer counters for routing decisions: failures, retries, fallbacks and served requests.
 * A no-op when no {@link MeterRegistry} is available.
 */
@Component
public class RoutingMetrics {

    private final MeterRegistry registry;

    @org.springframework.beans.factory.annotation.Autowired
    public RoutingMetrics(ObjectProvider<MeterRegistry> registry) {
        this.registry = registry.getIfAvailable();
    }

    /** No-op instance for tests. */
    public static RoutingMetrics none() {
        return new RoutingMetrics(null, true);
    }

    private RoutingMetrics(MeterRegistry registry, boolean unused) {
        this.registry = registry;
    }

    public void failure(String provider, LlmFailureKind kind) {
        count("llmate.router.failures", "provider", provider, "kind", kind.configKey());
    }

    public void retry(String provider, LlmFailureKind kind) {
        count("llmate.router.retries", "provider", provider, "kind", kind.configKey());
    }

    public void fallback(String from, String to, LlmFailureKind kind) {
        count("llmate.router.fallbacks", "from", from, "to", to, "reason", kind.configKey());
    }

    public void served(String target, int fallbackDepth) {
        count("llmate.router.served", "target", target, "fallback", fallbackDepth > 0 ? "true" : "false");
    }

    /** Time spent waiting before a retry (backoff / Retry-After). */
    public void retryWait(String provider, LlmFailureKind kind, java.time.Duration wait) {
        if (registry != null) {
            registry.timer("llmate.router.retry.wait", "provider", provider, "kind", kind.configKey())
                    .record(wait);
        }
    }

    private void count(String name, String... tags) {
        if (registry != null) {
            registry.counter(name, tags).increment();
        }
    }
}
