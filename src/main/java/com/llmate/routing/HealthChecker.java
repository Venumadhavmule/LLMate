package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.function.Predicate;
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
    private final Predicate<String> skip;
    private final Duration probeTimeout;
    private final Map<String, Result> results = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    /** Latest probe of one provider / deployment id. */
    public record Result(String id, boolean healthy, long checkedAtMillis, String error) { }

    public HealthChecker(ProviderRegistry registry, Cooldowns cooldowns, LlmateProperties props) {
        this(registry, cooldowns, props, id -> false);
    }

    /** @param skip ids that must not be probed (deployments with {@code health-check: false}) */
    public HealthChecker(ProviderRegistry registry, Cooldowns cooldowns, LlmateProperties props, Predicate<String> skip) {
        this.skip = skip;
        var c = props.getRouting().getHealthCheck();
        this.registry = registry;
        this.cooldowns = cooldowns;
        this.interval = c.getInterval();
        this.ttl = c.getInterval().multipliedBy(c.getStalenessFactor());
        this.probeTimeout = c.getInterval().compareTo(Duration.ofSeconds(10)) < 0 ? c.getInterval() : Duration.ofSeconds(10);
    }

    /** Stored results, by id; a result older than {@code interval x staleness-factor} no longer marks its target. */
    public List<Result> results() {
        return results.values().stream().sorted(java.util.Comparator.comparing(Result::id)).toList();
    }

    public Duration staleAfter() {
        return ttl;
    }

    public Duration interval() {
        return interval;
    }

    /** One pass over every adapter not skipped: probes run concurrently, each bounded by a timeout. Public for tests. */
    public void runOnce() {
        List<LlmProviderAdapter> targets = registry.all().stream().filter(a -> !skip.test(a.providerId())).toList();
        if (targets.isEmpty()) {
            return;
        }
        java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(Math.min(8, targets.size()), r -> {
            Thread t = new Thread(r, "llmate-health-probe");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (LlmProviderAdapter a : targets) {
                calls.add(a::isAvailable);
            }
            List<Future<Boolean>> futures = pool.invokeAll(calls, probeTimeout.toMillis(), TimeUnit.MILLISECONDS);
            for (int i = 0; i < targets.size(); i++) {
                String id = targets.get(i).providerId();
                boolean ok = false;
                String error = null;
                Future<Boolean> f = futures.get(i);
                try {
                    ok = f.get();
                    if (!ok) {
                        error = "not available";
                    }
                } catch (java.util.concurrent.CancellationException e) {
                    error = "probe timed out after " + probeTimeout;
                } catch (java.util.concurrent.ExecutionException e) {
                    error = String.valueOf(e.getCause());
                }
                results.put(id, new Result(id, ok, System.currentTimeMillis(), error));
                cooldowns.markProviderHealth(id, ok, ttl);
                if (!ok) {
                    log.warn("LLMate health check: provider '{}' is unhealthy ({})", id, error);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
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
