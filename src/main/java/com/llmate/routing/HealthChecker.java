package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Background health checks (LiteLLM health-check routing): every interval each registered adapter is asked
 * {@link LlmProviderAdapter#isAvailable()} off the request path, and the result is written to {@link Cooldowns}.
 * An unhealthy provider is skipped as a candidate (the usual safety nets keep the last candidates).
 */
public final class HealthChecker implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HealthChecker.class);

    private final ProviderRegistry registry;
    private final Cooldowns cooldowns;
    private final Duration interval;
    private final Duration ttl;
    private ScheduledExecutorService scheduler;

    public HealthChecker(ProviderRegistry registry, Cooldowns cooldowns, LlmateProperties props) {
        var c = props.getRouting().getHealthCheck();
        this.registry = registry;
        this.cooldowns = cooldowns;
        this.interval = c.getInterval();
        this.ttl = c.getInterval().multipliedBy(c.getStalenessFactor());
    }

    /** One pass over every adapter. Public for tests. */
    public void runOnce() {
        for (LlmProviderAdapter a : registry.all()) {
            boolean ok;
            try {
                ok = a.isAvailable();
            } catch (RuntimeException e) {
                ok = false;
            }
            cooldowns.markProviderHealth(a.providerId(), ok, ttl);
            if (!ok) {
                log.warn("LLMate health check: provider '{}' is unhealthy", a.providerId());
            }
        }
    }

    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llmate-health-check");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                runOnce();
            } catch (RuntimeException e) {
                log.warn("LLMate health check failed: {}", e.toString());
            }
        }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
