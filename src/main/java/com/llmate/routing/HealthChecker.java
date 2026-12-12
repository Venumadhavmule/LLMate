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

    private final boolean chatProbe;
    private volatile java.util.function.Function<String, String> modelOf = id -> null;

    /** Model to ping in {@code mode=chat}, by deployment id (null: use the adapter's own probe). */
    public void chatProbeModels(java.util.function.Function<String, String> modelOf) {
        this.modelOf = modelOf;
    }

    private Callable<Boolean> probeOf(LlmProviderAdapter a) {
        String model = chatProbe ? modelOf.apply(a.providerId()) : null;
        if (model == null) {
            return a::isAvailable;
        }
        return () -> {
            a.chat(com.llmate.model.LlmChatRequest.builder().model(model).userMessage("ping").maxTokens(1).build());
            return true;
        };
    }

    /** @param skip ids that must not be probed (deployments with {@code health-check: false}) */
    public HealthChecker(ProviderRegistry registry, Cooldowns cooldowns, LlmateProperties props, Predicate<String> skip) {
        this.skip = skip;
        var c = props.getRouting().getHealthCheck();
        this.chatProbe = "chat".equals(c.getMode());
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

    private volatile com.llmate.store.SharedStore store;
    private final String instanceId = java.util.UUID.randomUUID().toString();
    private final java.util.function.LongSupplier clock = System::currentTimeMillis;

    /**
     * One instance per interval probes (the holder of {@code health:probe-lock}) and writes {@code health:{id}};
     * the others read those results instead of probing. A store failure makes this instance probe on its own.
     */
    public void useSharedStore(com.llmate.store.SharedStore store) {
        this.store = store;
    }

    private static String healthKey(String id) {
        return "health:" + id;
    }

    private boolean isLeader() {
        com.llmate.store.SharedStore st = store;
        if (st == null) {
            return true;
        }
        try {
            return st.setIfAbsent("health:probe-lock", instanceId, Duration.ofMillis(interval.toMillis() * 9 / 10));
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void publish(Result r) {
        com.llmate.store.SharedStore st = store;
        if (st == null) {
            return;
        }
        try {
            String json = "{\"healthy\":" + r.healthy() + ",\"checkedAt\":" + r.checkedAtMillis() + ",\"error\":"
                    + (r.error() == null ? "null" : "\"" + r.error().replace("\\", "\\\\").replace("\"", "\\\"") + "\"") + "}";
            st.set(healthKey(r.id()), json, ttl);
        } catch (RuntimeException e) {
            log.debug("LLMate: health result not written to the shared store: {}", e.toString());
        }
    }

    /** Takes over the results the probing instance published; false when the store could not be read. */
    private boolean readShared(List<LlmProviderAdapter> targets) {
        try {
            var keys = targets.stream().map(a -> healthKey(a.providerId())).toList();
            Map<String, String> found = store.getMany(keys);
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            for (LlmProviderAdapter a : targets) {
                String json = found.get(healthKey(a.providerId()));
                if (json == null) {
                    continue;
                }
                var n = mapper.readTree(json);
                long at = n.path("checkedAt").asLong();
                boolean ok = n.path("healthy").asBoolean(true);
                String err = n.path("error").isNull() ? null : n.path("error").asText();
                results.put(a.providerId(), new Result(a.providerId(), ok, at, err));
                Duration left = ttl.minusMillis(Math.max(0, clock.getAsLong() - at));
                if (!left.isNegative() && !left.isZero()) {
                    cooldowns.markProviderHealth(a.providerId(), ok, left);
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** One pass over every adapter not skipped: probes run concurrently, each bounded by a timeout. Public for tests. */
    public void runOnce() {
        List<LlmProviderAdapter> targets = registry.all().stream().filter(a -> !skip.test(a.providerId())).toList();
        if (targets.isEmpty()) {
            return;
        }
        if (!isLeader() && readShared(targets)) {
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
                calls.add(probeOf(a));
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
                Result res = new Result(id, ok, clock.getAsLong(), error);
                results.put(id, res);
                publish(res);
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
