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

    /**
     * Gauges of the cooldown state: {@code llmate.router.cooldowns.active} (targets cooling down now) and, per
     * deployment, {@code llmate.router.deployment.state} (1 available, 0 cooling down; LiteLLM
     * {@code litellm_deployment_state}). Deployments created later (wildcards) are not listed.
     */
    public void bindCooldownGauges(Cooldowns cooldowns, DeploymentRegistry deployments) {
        if (registry == null) {
            return;
        }
        io.micrometer.core.instrument.Gauge.builder("llmate.router.cooldowns.active", cooldowns,
                c -> c.active().size()).register(registry);
        for (String g : deployments.groups()) {
            for (Deployment d : deployments.deployments(g)) {
                String key = d.id() + "/" + d.model();
                io.micrometer.core.instrument.Gauge.builder("llmate.router.deployment.state", cooldowns,
                        c -> c.isCoolingDown(key) ? 0 : 1).tag("target", key).tag("group", g).register(registry);
                // LiteLLM litellm_remaining_requests / _tokens: what is left of the minute's rpm / tpm (only for capped deployments)
                if (d.rpm() > 0) {
                    io.micrometer.core.instrument.Gauge.builder("llmate.router.deployment.remaining.requests", deployments,
                            r -> r.remaining(d)[0]).tag("target", key).tag("group", g).register(registry);
                }
                if (d.tpm() > 0) {
                    io.micrometer.core.instrument.Gauge.builder("llmate.router.deployment.remaining.tokens", deployments,
                            r -> r.remaining(d)[1]).tag("target", key).tag("group", g).register(registry);
                }
                // llmate.router.remaining{kind}: the input / output token and day windows, for the capped kinds only
                String[] kinds = { "input-tokens", "output-tokens", "requests-day", "tokens-day" };
                for (int i = 0; i < kinds.length; i++) {
                    int idx = DeploymentRegistry.REMAINING_INPUT_TOKENS + i;
                    if (deployments.remaining(d)[idx] >= 0) {
                        io.micrometer.core.instrument.Gauge.builder("llmate.router.remaining", deployments,
                                r -> r.remaining(d)[idx]).tag("target", key).tag("group", g).tag("kind", kinds[i])
                                .register(registry);
                    }
                }
            }
        }
    }

    /**
     * {@code llmate.router.queue.waiting{group}}: requests waiting in each group's admission line now. Only groups
     * known at startup are listed (wildcard groups created later are not).
     */
    public void bindQueueGauges(AdmissionQueue queue, java.util.Collection<String> groups) {
        if (registry == null) {
            return;
        }
        for (String g : groups) {
            io.micrometer.core.instrument.Gauge.builder("llmate.router.queue.waiting", queue,
                    q -> q.waiting(g)).tag("group", g).register(registry);
        }
        // llmate.router.queue.wait{group}: time spent in the line, served or timed out
        queue.onWaitEnd((g, ms) -> io.micrometer.core.instrument.Timer.builder("llmate.router.queue.wait")
                .tag("group", g).register(registry).record(ms, java.util.concurrent.TimeUnit.MILLISECONDS));
    }

    /**
     * {@code llmate.router.dynamic_queue.waiting{target,group}} (attempts waiting on a deployment now) and
     * {@code llmate.router.dynamic_queue.state{target,group}} (0 healthy, 1 congested), for the deployments known at startup.
     */
    public void bindDynamicQueueGauges(CongestionGate gate, DeploymentRegistry deployments) {
        if (registry == null) {
            return;
        }
        for (String g : deployments.groups()) {
            for (Deployment d : deployments.deployments(g)) {
                String key = d.id() + "/" + d.model();
                io.micrometer.core.instrument.Gauge.builder("llmate.router.dynamic_queue.waiting", gate,
                        q -> q.waiting(key)).tag("target", key).tag("group", g).register(registry);
                io.micrometer.core.instrument.Gauge.builder("llmate.router.dynamic_queue.state", gate,
                        q -> q.congested(key) ? 1 : 0).tag("target", key).tag("group", g).register(registry);
            }
        }
    }

    /** No-op instance for tests. */
    public static RoutingMetrics none() {
        return new RoutingMetrics(null, true);
    }

    private RoutingMetrics(MeterRegistry registry, boolean unused) {
        this.registry = registry;
    }

    public void failure(String provider, LlmFailureKind kind) {
        failure(provider, null, kind);
    }

    /** As above, tagged with the model group of the deployment (null: none). */
    public void failure(String provider, String group, LlmFailureKind kind) {
        count("llmate.router.failures", "provider", provider, "group", group == null ? "-" : group, "kind", kind.configKey());
        notifyAll(l -> l.onFailure(provider, kind));
    }

    public void retry(String provider, LlmFailureKind kind) {
        retry(provider, null, kind);
    }

    public void retry(String provider, String group, LlmFailureKind kind) {
        count("llmate.router.retries", "provider", provider, "group", group == null ? "-" : group, "kind", kind.configKey());
        notifyAll(l -> l.onRetry(provider, kind));
    }

    public void fallback(String from, String to, LlmFailureKind kind) {
        fallback(from, to, null, kind);
    }

    /** {@code group}: the model group of the target that failed (null: none). */
    public void fallback(String from, String to, String group, LlmFailureKind kind) {
        count("llmate.router.fallbacks", "from", from, "to", to, "group", group == null ? "-" : group, "reason", kind.configKey());
        notifyAll(l -> l.onFallback(from, to, kind));
    }

    /** An attempt is about to be sent to a target. */
    public void attempt(String target) {
        notifyAll(l -> l.onAttempt(target));
    }

    public void cache(boolean hit) {
        cache(hit, null);
    }

    /** Cache hit / miss, tagged by the requested model or group when known. */
    public void cache(boolean hit, String group) {
        if (hit) {
            notifyAll(l -> l.onCacheHit(group));
        }
        String name = hit ? "llmate.cache.hits" : "llmate.cache.misses";
        if (group == null || group.isBlank()) {
            count(name);
        } else {
            count(name, "group", group);
        }
    }

    /** True when at least one {@link RoutingListener} is registered. */
    public boolean hasListeners() {
        return !listeners.isEmpty();
    }

    /** Hands the final {@link RoutingDecision} of a call to the listeners. */
    public void decision(RoutingDecision decision) {
        notifyAll(l -> l.onDecision(decision));
    }

    public void served(String target, int fallbackDepth) {
        served(target, null, fallbackDepth);
    }

    public void served(String target, String group, int fallbackDepth) {
        count("llmate.router.served", "target", target, "group", group == null ? "-" : group, "fallback", fallbackDepth > 0 ? "true" : "false");
        notifyAll(l -> l.onServed(target, fallbackDepth));
    }

    /** Time spent waiting before a retry (backoff / Retry-After). */
    public void retryWait(String provider, LlmFailureKind kind, java.time.Duration wait) {
        retryWait(provider, null, kind, wait);
    }

    public void retryWait(String provider, String group, LlmFailureKind kind, java.time.Duration wait) {
        if (registry != null) {
            registry.timer("llmate.router.retry.wait", "provider", provider, "group", group == null ? "-" : group, "kind", kind.configKey())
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

    /** Cost of a served call, summed per provider and model ({@code llmate.cost.total}); unpriced calls are skipped. */
    public void cost(String provider, String model, double amount) {
        cost(provider, model, amount, null);
    }

    /** USD saved by the complexity router against the hardest tier's priciest model ({@code llmate.router.savings}). */
    public void savings(String tier, double amount) {
        if (registry != null && amount > 0) {
            registry.counter("llmate.router.savings", "tier", String.valueOf(tier)).increment(amount);
        }
    }

    /** As above, plus a {@code tenant} tag when the request names a tenant (no tag otherwise, to bound cardinality). */
    public void cost(String provider, String model, double amount, String tenant) {
        if (registry != null && amount > 0) {
            var tags = new java.util.ArrayList<>(java.util.List.of("provider", String.valueOf(provider),
                    "model", String.valueOf(model), "deployment", provider + "/" + model));
            if (tenant != null && !tenant.isBlank()) {
                tags.add("tenant");
                tags.add(tenant);
            }
            registry.counter("llmate.cost.total", tags.toArray(new String[0])).increment(amount);
        }
    }

    /** A call routed by an auto (semantic) router: its name and the route chosen ({@code default} or {@code error} when none). */
    public void autoRoute(String router, String route) {
        count("llmate.router.auto", "router", router, "route", route);
    }

    /** A call routed by the complexity router, per tier ({@code llmate.router.complexity}). */
    public void complexity(String tier) {
        count("llmate.router.complexity", "tier", tier);
    }

    private void count(String name, String... tags) {
        if (registry != null) {
            registry.counter(name, tags).increment();
        }
    }
}
