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
    private final java.util.List<RoutingListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    @org.springframework.beans.factory.annotation.Autowired
    public RoutingMetrics(ObjectProvider<MeterRegistry> registry, ObjectProvider<RoutingListener> listeners) {
        this.registry = registry.getIfAvailable();
        listeners.orderedStream().forEach(this.listeners::add);
    }

    public RoutingMetrics(ObjectProvider<MeterRegistry> registry) {
        this.registry = registry.getIfAvailable();
    }

    public void addListener(RoutingListener l) {
        listeners.add(l);
    }

    private void notifyAll(java.util.function.Consumer<RoutingListener> event) {
        for (RoutingListener l : listeners) {
            try {
                event.accept(l);
            } catch (RuntimeException e) {
                // a listener must never break routing
            }
        }
    }

    /** A deployment entered cooldown. */
    public void cooldown(String target, java.time.Duration duration, LlmFailureKind kind) {
        count("llmate.router.cooldowns", "target", target, "kind", kind.configKey());
        notifyAll(l -> l.onCooldown(target, duration, kind));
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
        notifyAll(l -> l.onFailure(provider, kind));
    }

    public void retry(String provider, LlmFailureKind kind) {
        count("llmate.router.retries", "provider", provider, "kind", kind.configKey());
        notifyAll(l -> l.onRetry(provider, kind));
    }

    public void fallback(String from, String to, LlmFailureKind kind) {
        count("llmate.router.fallbacks", "from", from, "to", to, "reason", kind.configKey());
        notifyAll(l -> l.onFallback(from, to, kind));
    }

    public void cache(boolean hit) {
        count(hit ? "llmate.cache.hits" : "llmate.cache.misses");
    }

    public void served(String target, int fallbackDepth) {
        count("llmate.router.served", "target", target, "fallback", fallbackDepth > 0 ? "true" : "false");
        notifyAll(l -> l.onServed(target, fallbackDepth));
    }

    /** Time spent waiting before a retry (backoff / Retry-After). */
    public void retryWait(String provider, LlmFailureKind kind, java.time.Duration wait) {
        if (registry != null) {
            registry.timer("llmate.router.retry.wait", "provider", provider, "kind", kind.configKey())
                    .record(wait);
        }
    }

    /** Latency of a successful call on a deployment ({@code ttft=true}: time to first stream chunk). */
    public void deploymentLatency(String target, long millis, boolean ttft) {
        if (registry != null && millis >= 0) {
            registry.timer(ttft ? "llmate.router.deployment.ttft" : "llmate.router.deployment.latency", "target", target)
                    .record(java.time.Duration.ofMillis(millis));
        }
    }

    private void count(String name, String... tags) {
        if (registry != null) {
            registry.counter(name, tags).increment();
        }
    }
}
