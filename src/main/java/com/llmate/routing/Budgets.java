package com.llmate.routing;

import com.llmate.store.SharedStore;
import com.llmate.store.TieredCache;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Spend per window for providers and deployments (LiteLLM {@code provider_budget_config}, deployment
 * {@code max_budget} / {@code budget_duration}). A window is a fixed counter whose ttl starts at the first write
 * ({@code spend:{name}:{seconds}}), so it resets by itself; with a shared store every instance adds to the same counter.
 */
public final class Budgets {

    /** One limit: {@code limit} cost units per {@code period}. */
    public record Limit(double limit, Duration period) { }

    private final Map<String, Limit> limits = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private volatile TieredCache spend;

    public Budgets(LongSupplier clock) {
        this.clock = clock;
        this.spend = new TieredCache(null, Duration.ofSeconds(5), Duration.ofSeconds(1), clock);
    }

    /** Names are {@code provider:<id>}, {@code deployment:<id>}, {@code tag:<t>} or {@code tenant:<id>}, lower case. */
    public void set(String name, Limit limit) {
        limits.put(name.toLowerCase(Locale.ROOT), limit);
    }

    public boolean isEmpty() {
        return limits.isEmpty();
    }

    public Map<String, Limit> all() {
        return Map.copyOf(limits);
    }

    /** Spend of every instance goes to {@code store} (pushed every {@code syncInterval}); null = this process only. */
    public void useSharedStore(SharedStore store, Duration syncInterval, Duration readThrottle) {
        TieredCache old = spend;
        TieredCache c = new TieredCache(store, Duration.ofSeconds(5), readThrottle, clock);
        if (store != null) {
            c.startFlushing(syncInterval);
        }
        spend = c;
        old.close();
    }

    public boolean flushShared() {
        return spend.flush();
    }

    private static String key(String name, Limit l) {
        return "spend:" + name + ":" + l.period().toSeconds();
    }

    /** Adds {@code cost} to the windows of the provider and the deployment that served the call. */
    public void record(String providerId, String deploymentId, double cost) {
        if (cost <= 0 || limits.isEmpty()) {
            return;
        }
        for (String name : names(providerId, deploymentId)) {
            Limit l = limits.get(name);
            if (l != null) {
                spend.queueIncrement(key(name, l), cost, l.period());
            }
        }
    }

    /** Adds {@code cost} to the windows of the given names ({@code tag:<t>}, {@code tenant:<id>}); names without a budget are ignored. */
    public void recordNames(List<String> names, double cost) {
        if (cost <= 0 || limits.isEmpty()) {
            return;
        }
        for (String name : names) {
            Limit l = limits.get(name.toLowerCase(Locale.ROOT));
            if (l != null) {
                spend.queueIncrement(key(name.toLowerCase(Locale.ROOT), l), cost, l.period());
            }
        }
    }

    /** The first of {@code names} whose budget is used up, or null. */
    public String firstOver(List<String> names) {
        for (String name : names) {
            if (isOver(name)) {
                return name;
            }
        }
        return null;
    }

    /** Budget names of a request: {@code tenant:<id>} and one {@code tag:<t>} per tag. */
    public static List<String> requestNames(String tenant, java.util.Collection<String> tags) {
        List<String> out = new java.util.ArrayList<>();
        if (tenant != null && !tenant.isBlank()) {
            out.add("tenant:" + tenant.trim());
        }
        tags.forEach(t -> out.add("tag:" + t));
        return out;
    }

    private static List<String> names(String providerId, String deploymentId) {
        return List.of("provider:" + String.valueOf(providerId).toLowerCase(Locale.ROOT),
                "deployment:" + String.valueOf(deploymentId).toLowerCase(Locale.ROOT));
    }

    /** Spend so far in the current window of {@code name}; 0 when it has no budget. */
    public double spent(String name) {
        Limit l = limits.get(name.toLowerCase(Locale.ROOT));
        if (l == null) {
            return 0;
        }
        String k = key(name.toLowerCase(Locale.ROOT), l);
        double local = spend.localNumberOf(k);
        String v = spend.getMany(List.of(k)).get(k);
        try {
            return Math.max(local, v == null ? 0 : Double.parseDouble(v));
        } catch (NumberFormatException e) {
            return local;
        }
    }

    /** Money left in the current window of {@code name}; positive infinity when it has no budget. */
    public double remaining(String name) {
        Limit l = limits.get(name.toLowerCase(Locale.ROOT));
        return l == null ? Double.POSITIVE_INFINITY : Math.max(0, l.limit() - spent(name));
    }

    public boolean isOver(String name) {
        Limit l = limits.get(name.toLowerCase(Locale.ROOT));
        return l != null && spent(name) >= l.limit();
    }

    /** True when the provider's or the deployment's budget is used up. */
    public boolean isOver(String providerId, String deploymentId) {
        if (limits.isEmpty()) {
            return false;
        }
        return names(providerId, deploymentId).stream().anyMatch(this::isOver);
    }
}
