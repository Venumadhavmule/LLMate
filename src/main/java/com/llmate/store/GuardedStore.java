package com.llmate.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Wraps any {@link SharedStore} with what LiteLLM's {@code RedisCache} adds: a key namespace, a circuit breaker
 * (default 5 consecutive failures, open for 60 s, then one trial call) and one log line per outage instead of one per
 * call. A failing or refused call throws {@link SharedStoreException}; callers fall back to local state.
 */
public final class GuardedStore implements SharedStore {

    private static final Logger log = LoggerFactory.getLogger(GuardedStore.class);

    private final SharedStore delegate;
    private final String prefix;
    private final int failureThreshold;
    private final long recoveryMs;
    private final LongSupplier clock;
    private int failures;
    private long openUntil;
    private boolean trial;
    private boolean loggedOutage;

    public GuardedStore(SharedStore delegate, String namespace, int failureThreshold, Duration recovery, LongSupplier clockMillis) {
        this.delegate = delegate;
        this.prefix = namespace == null || namespace.isBlank() ? "" : namespace + ":";
        this.failureThreshold = Math.max(1, failureThreshold);
        this.recoveryMs = recovery.toMillis();
        this.clock = clockMillis;
    }

    public GuardedStore(SharedStore delegate, String namespace) {
        this(delegate, namespace, 5, Duration.ofSeconds(60), System::currentTimeMillis);
    }

    /** "closed", "open" or "half-open". */
    public synchronized String state() {
        if (openUntil == 0) {
            return "closed";
        }
        return clock.getAsLong() < openUntil ? "open" : "half-open";
    }

    private String k(String key) {
        return prefix.isEmpty() || key.startsWith(prefix) ? key : prefix + key;
    }

    private synchronized void admit() {
        if (openUntil == 0) {
            return;
        }
        if (clock.getAsLong() < openUntil) {
            throw new SharedStoreException("shared store breaker is open", true);
        }
        if (trial) {
            throw new SharedStoreException("shared store breaker is open (trial in progress)", true);
        }
        trial = true;
    }

    private synchronized void succeeded() {
        failures = 0;
        openUntil = 0;
        trial = false;
        if (loggedOutage) {
            loggedOutage = false;
            log.info("LLMate shared store is back");
        }
    }

    private synchronized void failed(RuntimeException e) {
        trial = false;
        failures++;
        if (failures >= failureThreshold) {
            openUntil = clock.getAsLong() + recoveryMs;
        }
        if (!loggedOutage) {
            loggedOutage = true;
            log.warn("LLMate shared store failed, serving from local state: {}", e.toString());
        }
    }

    private <T> T call(Supplier<T> op) {
        admit();
        try {
            T r = op.get();
            succeeded();
            return r;
        } catch (SharedStoreException | UnsupportedOperationException e) {
            if (e instanceof SharedStoreException) {
                failed(e);
            } else {
                succeeded();
            }
            throw e;
        } catch (RuntimeException e) {
            failed(e);
            throw new SharedStoreException("shared store call failed", e);
        }
    }

    @Override
    public Optional<String> get(String key) {
        return call(() -> delegate.get(k(key)));
    }

    @Override
    public Map<String, String> getMany(Collection<String> keys) {
        Map<String, String> back = new HashMap<>();
        for (String key : keys) {
            back.put(k(key), key);
        }
        Map<String, String> got = call(() -> delegate.getMany(back.keySet()));
        Map<String, String> out = new HashMap<>();
        got.forEach((nk, v) -> out.put(back.getOrDefault(nk, nk), v));
        return out;
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        call(() -> {
            delegate.set(k(key), value, ttl);
            return null;
        });
    }

    @Override
    public boolean setIfAbsent(String key, String value, Duration ttl) {
        return call(() -> delegate.setIfAbsent(k(key), value, ttl));
    }

    @Override
    public boolean delete(String key) {
        return call(() -> delegate.delete(k(key)));
    }

    @Override
    public double increment(String key, double delta, Duration ttl) {
        return call(() -> delegate.increment(k(key), delta, ttl));
    }

    @Override
    public double incrementWithFloor(String key, double delta, Duration ttl) {
        return call(() -> delegate.incrementWithFloor(k(key), delta, ttl));
    }

    @Override
    public Increment incrementIfBelow(String key, double delta, double limit, Duration ttl) {
        return call(() -> delegate.incrementIfBelow(k(key), delta, limit, ttl));
    }

    @Override
    public String claim(String key, String candidate, Duration ttl, Predicate<String> stillEligible) {
        return call(() -> delegate.claim(k(key), candidate, ttl, stillEligible));
    }

    @Override
    public boolean compareAndSet(String key, String expected, String next, Duration ttl) {
        return call(() -> delegate.compareAndSet(k(key), expected, next, ttl));
    }

    @Override
    public boolean compareAndDelete(String key, String expected) {
        return call(() -> delegate.compareAndDelete(k(key), expected));
    }

    @Override
    public Optional<Duration> ttl(String key) {
        return call(() -> delegate.ttl(k(key)));
    }

    @Override
    public boolean expire(String key, Duration ttl) {
        return call(() -> delegate.expire(k(key), ttl));
    }

    /** Probes the backend; never throws, and a refused call (open breaker) is "not alive". */
    @Override
    public boolean ping() {
        try {
            return call(delegate::ping);
        } catch (SharedStoreException e) {
            return false;
        }
    }

    @Override
    public Set<Capability> capabilities() {
        return delegate.capabilities();
    }

    @Override
    public long publish(String channel, String message) {
        return call(() -> delegate.publish(k(channel), message));
    }

    @Override
    public Subscription subscribe(String channel, Consumer<String> listener) {
        return call(() -> delegate.subscribe(k(channel), listener));
    }

    @Override
    public Collection<String> scan(String prefixToScan) {
        Collection<String> keys = call(() -> delegate.scan(k(prefixToScan)));
        return keys.stream().map(x -> prefix.isEmpty() || !x.startsWith(prefix) ? x : x.substring(prefix.length())).toList();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
