package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Failure memory of the router (simplified port of LiteLLM {@code health.rs} cooldown rule).
 *
 * <p>A target (key = {@code provider/model}) that keeps failing is put to sleep for the cooldown time
 * and skipped when it is a <b>fallback</b> candidate. The primary target of a request is never skipped:
 * with one candidate per group (no deployments yet) a cooldown there would turn into an outage
 * (LiteLLM's single-deployment protection). Disabled by default ({@code llmate.routing.cooldown.enabled}).
 *
 * <p>Rule: only failures in {@link #cooldownRequired} count (429, 401, 402, 404, 408, every 5xx; never
 * a bare connection error, never a caller error). A rate limit cools down at once; the others when
 * more than {@code allowedFails} failures happened within the cooldown window. The cooldown lasts the
 * provider's {@code Retry-After} when given (capped at {@code maxTime}), else the default time.
 */
public final class Cooldowns {

    private final boolean enabled;
    private final int allowedFails;
    private final Duration time;
    private final Duration maxTime;
    private final Map<String, Integer> perErrorAllowedFails;
    private final double failureRatio;
    private final int ratioMinRequests;
    private final int soloBusyRequests;
    private final java.util.Set<String> solo = ConcurrentHashMap.newKeySet();
    private long lastSweep;
    private volatile LongSupplier clockMillis = System::currentTimeMillis;

    /** Per-key cooldown length (deployment {@code cooldown-time}); wins over Retry-After and the default. */
    private final Map<String, Duration> keyTime = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();
    private final Map<String, Long> until = new ConcurrentHashMap<>();
    /** Per key: {minuteStart, requests, failures}; not cleared by a success (LiteLLM per-minute counters). */
    private final Map<String, long[]> minute = new ConcurrentHashMap<>();

    /** Provider id (lower case) to the instant until which a health check found it unhealthy. */
    private final Map<String, Long> unhealthy = new ConcurrentHashMap<>();
    private final boolean healthRouting;

    /** Notified when a key enters cooldown. */
    @FunctionalInterface
    public interface CooldownListener {
        void onCooldown(String key, Duration duration, LlmFailureKind kind);
    }

    private volatile CooldownListener listener;
    /** Cooldowns and allowed-fails counts shared with the other instances; null = this process only. */
    private volatile com.llmate.store.TieredCache shared;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Shares cooldowns through the store (LiteLLM {@code deployment:{id}:cooldown} and {@code ...:allowed_fails}): a
     * cooldown set here is seen by the other instances within {@code readThrottle}, and failures count fleet-wide. A store
     * failure leaves the local behaviour untouched.
     */
    public void useSharedStore(com.llmate.store.SharedStore store, Duration readThrottle) {
        this.shared = store == null ? null : new com.llmate.store.TieredCache(store, Duration.ofSeconds(5), readThrottle,
                () -> clockMillis.getAsLong());
    }

    private static String cooldownKey(String key) {
        return "deployment:" + key + ":cooldown";
    }

    private void publish(String key, Duration d, LlmException failure, long now) {
        com.llmate.store.TieredCache sh = shared;
        if (sh == null) {
            return;
        }
        String json = "{\"exception_received\":\"" + failure.failureKind() + "\",\"status_code\":\""
                + failure.upstreamStatus() + "\",\"timestamp\":" + now / 1000.0 + ",\"cooldown_time\":"
                + d.toMillis() / 1000.0 + "}";
        sh.set(cooldownKey(key), json, d);
    }

    /** True (and remembered locally) when another instance put {@code key} into a cooldown that is still running. */
    private boolean remoteCooling(String key) {
        com.llmate.store.TieredCache sh = shared;
        if (sh == null) {
            return false;
        }
        String ck = cooldownKey(key);
        String v = sh.getMany(java.util.List.of(ck)).get(ck);
        if (v == null) {
            return false;
        }
        try {
            var n = JSON.readTree(v);
            long end = (long) ((n.path("timestamp").asDouble() + n.path("cooldown_time").asDouble()) * 1000);
            if (end > clockMillis.getAsLong()) {
                until.put(key, end);
                return true;
            }
        } catch (Exception e) {
            // an entry we cannot read is not a cooldown
        }
        return false;
    }

    public void setCooldownListener(CooldownListener l) {
        this.listener = l;
    }

    public Cooldowns(LlmateProperties props) {
        this.healthRouting = props.getRouting().getHealthCheck().isEnabled();
        LlmateProperties.CooldownConfig c = props.getRouting().getCooldown();
        this.enabled = c.isEnabled();
        this.allowedFails = Math.max(0, c.getAllowedFails());
        this.time = c.getTime();
        this.maxTime = c.getMaxTime();
        this.failureRatio = c.getFailureRatio();
        this.ratioMinRequests = Math.max(1, c.getRatioMinRequests());
        this.soloBusyRequests = Math.max(1, c.getSoloBusyRequests());
        this.perErrorAllowedFails = Map.copyOf(c.getPerErrorAllowedFails());
    }

    /** Drops expired cooldowns and failure windows so the maps stay bounded; runs at most once per window. */
    private void sweep(long now) {
        synchronized (this) {
            if (now - lastSweep < Math.max(1000, time.toMillis())) {
                return;
            }
            lastSweep = now;
        }
        until.values().removeIf(u -> u <= now);
        minute.values().removeIf(m -> {
            synchronized (m) {
                return now - m[0] >= 60_000;
            }
        });
        long windowStart = now - time.toMillis();
        failures.entrySet().removeIf(e -> {
            Deque<Long> q = e.getValue();
            synchronized (q) {
                return q.isEmpty() || q.peekLast() < windowStart;
            }
        });
    }

    /** Number of tracked keys (failure windows + active cooldowns); tests and diagnostics. */
    int trackedKeys() {
        return failures.size() + until.size(); // minute counters are swept after 60 s
    }

    public void setKeyCooldown(String key, Duration d) {
        if (d != null) {
            keyTime.put(key, d);
        }
    }

    /** Marks the only deployment of its group: it cools down only when busy and everything failed. */
    public void markSolo(String key) {
        solo.add(key);
    }

    public boolean enabled() {
        return enabled;
    }

    /** Tests only: replace the clock. */
    public void setClock(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    /** LiteLLM {@code _is_cooldown_required}: which failures may cool a target down. */
    static boolean cooldownRequired(LlmException f) {
        LlmFailureKind k = f.failureKind();
        int status = f.upstreamStatus();
        if (k == LlmFailureKind.CONNECTION || k == LlmFailureKind.CONTEXT_WINDOW_EXCEEDED
                || k == LlmFailureKind.CONTENT_POLICY) {
            return false;
        }
        if (status < 0) {
            return k == LlmFailureKind.RATE_LIMIT || k == LlmFailureKind.AUTHENTICATION
                    || k == LlmFailureKind.NOT_FOUND || k == LlmFailureKind.TIMEOUT;
        }
        return status >= 500 || status == 429 || status == 401 || status == 402 || status == 404
                || status == 408;
    }

    public void onSuccess(String key) {
        if (!enabled) {
            return;
        }
        count(key, clockMillis.getAsLong(), false);
        failures.remove(key);
        if (until.remove(key) != null && shared != null) {
            shared.delete(cooldownKey(key));
        }
    }

    /** Counts a request in the key's current minute and returns {requests, failures}. */
    private long[] count(String key, long now, boolean failed) {
        long[] m = minute.computeIfAbsent(key, k -> new long[] {now, 0, 0});
        synchronized (m) {
            if (now - m[0] >= 60_000) {
                m[0] = now;
                m[1] = 0;
                m[2] = 0;
            }
            m[1]++;
            if (failed) {
                m[2]++;
            }
            return new long[] {m[1], m[2]};
        }
    }

    public void onFailure(String key, LlmException failure) {
        if (!enabled) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (!cooldownRequired(failure)) {
            return;
        }
        sweep(now);
        long[] rf = count(key, now, true);
        boolean ratioTripped = failureRatio > 0 && rf[0] >= ratioMinRequests
                && (double) rf[1] / rf[0] >= failureRatio;
        int allowed = perErrorAllowedFails.getOrDefault(failure.failureKind().configKey(), allowedFails);
        boolean immediate = failure.failureKind() == LlmFailureKind.RATE_LIMIT;
        int count;
        Deque<Long> q = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            long windowStart = now - time.toMillis();
            while (!q.isEmpty() && q.peekFirst() < windowStart) {
                q.pollFirst();
            }
            q.addLast(now);
            count = q.size();
        }
        com.llmate.store.TieredCache sh = shared;
        if (sh != null) { // fleet-wide count: a fixed window of the cooldown time that starts at the first failure
            count = Math.max(count, (int) sh.increment("deployment:" + key + ":allowed_fails", 1, time));
        }
        boolean trip = immediate || count > allowed || ratioTripped;
        if (trip && solo.contains(key) && !(rf[0] >= soloBusyRequests && rf[1] == rf[0])) {
            return; // LiteLLM: a lone deployment is never cooled unless busy and failing every request
        }
        if (trip) {
            Duration d = keyTime.get(key);
            if (d == null) {
                d = failure.retryAfter() != null ? failure.retryAfter() : time;
                if (d.compareTo(maxTime) > 0) {
                    d = maxTime;
                }
            }
            until.put(key, now + d.toMillis());
            publish(key, d, failure, now);
            CooldownListener l = listener;
            if (l != null) {
                l.onCooldown(key, d, failure.failureKind());
            }
        }
    }

    /**
     * Result of a health check on a provider / deployment id: unhealthy ones are treated as cooling down for
     * {@code ttl}; a healthy result clears the mark. No effect unless health-check routing is enabled.
     */
    public void markProviderHealth(String providerId, boolean healthy, Duration ttl) {
        String id = providerId.toLowerCase(java.util.Locale.ROOT);
        if (healthy) {
            unhealthy.remove(id);
        } else {
            unhealthy.put(id, clockMillis.getAsLong() + ttl.toMillis());
        }
    }

    /**
     * Availability for status endpoints: the stored background health result when health checks are enabled
     * (no probe on the request path), otherwise a direct {@code isAvailable()} probe as before.
     */
    public boolean isAvailable(com.llmate.provider.LlmProviderAdapter a) {
        return healthRouting ? !providerUnhealthy(a.providerId()) : a.isAvailable();
    }

    private boolean providerUnhealthy(String key) {
        if (!healthRouting || unhealthy.isEmpty()) {
            return false;
        }
        int slash = key.indexOf('/');
        String id = (slash < 0 ? key : key.substring(0, slash)).toLowerCase(java.util.Locale.ROOT);
        Long u = unhealthy.get(id);
        if (u == null) {
            return false;
        }
        if (clockMillis.getAsLong() >= u) {
            unhealthy.remove(id, u);
            return false;
        }
        return true;
    }

    public boolean isCoolingDown(String key) {
        if (providerUnhealthy(key)) {
            return true;
        }
        if (!enabled) {
            return false;
        }
        Long u = until.get(key);
        if (u == null) {
            return remoteCooling(key);
        }
        if (clockMillis.getAsLong() >= u) {
            until.remove(key, u);
            return remoteCooling(key);
        }
        return true;
    }

    /** Keys currently cooling down, restricted to one provider id ({@code provider/...}). */
    public Map<String, Duration> activeFor(String providerId) {
        Map<String, Duration> m = new java.util.TreeMap<>();
        String prefix = providerId.toLowerCase() + "/";
        active().forEach((k, d) -> {
            if (k.toLowerCase().startsWith(prefix)) {
                m.put(k, d);
            }
        });
        return m;
    }

    /** Keys currently cooling down, with the remaining time. */
    public Map<String, Duration> active() {
        Map<String, Duration> m = new java.util.TreeMap<>();
        long now = clockMillis.getAsLong();
        until.forEach((k, u) -> {
            if (u > now) {
                m.put(k, Duration.ofMillis(u - now));
            }
        });
        return m;
    }
}
