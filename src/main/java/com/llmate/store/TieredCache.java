package com.llmate.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Memory in front of a {@link SharedStore} (LiteLLM {@code DualCache}). Reads: memory, then the store with the value
 * written back to memory. Writes: memory first, then the store. Counters: incremented locally, the store total wins when
 * it answers. Any {@link SharedStoreException} is swallowed and the local answer served; a failed read is never cached as
 * empty. With no store it is a plain in-process cache.
 *
 * <p>Hot counters use {@link #queueIncrement}: the local value moves at once, the deltas go to the store in
 * {@link #flush()} (every {@code sync-interval} when {@link #startFlushing} is on) and the store totals are merged back with
 * LiteLLM's rule: a local value already ahead of the store is kept, otherwise {@code store total + what arrived meanwhile}.
 */
public final class TieredCache implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TieredCache.class);
    private static final int MAX_ENTRIES = 50_000;

    private record Mem(String value, long expiresAt) { // 0 = never
    }

    private record Pending(double delta, Duration ttl) {
    }

    private final SharedStore store;
    private final LongSupplier clock;
    private final Duration memoryTtl;
    private final long readThrottleMs;
    private final Map<String, Mem> memory = new LinkedHashMap<>();
    private final Map<String, Long> lastStoreRead = new LinkedHashMap<>();
    private final Map<String, Pending> queue = new HashMap<>();
    private ScheduledExecutorService flusher;

    /**
     * @param store         null for memory only
     * @param memoryTtl     upper bound of how long a value lives in memory (backfills and writes); null = the value's own ttl
     * @param readThrottle  a key that missed is not asked from the store again within this time in {@link #getMany}
     */
    public TieredCache(SharedStore store, Duration memoryTtl, Duration readThrottle, LongSupplier clockMillis) {
        this.store = store;
        this.memoryTtl = memoryTtl;
        this.readThrottleMs = readThrottle == null ? 0 : readThrottle.toMillis();
        this.clock = clockMillis;
    }

    public TieredCache(SharedStore store) {
        this(store, Duration.ofSeconds(5), Duration.ofSeconds(1), System::currentTimeMillis);
    }

    public boolean hasStore() {
        return store != null;
    }

    // ---- memory tier (all under the monitor) ----

    private long expiry(Duration ttl) {
        Duration d = ttl;
        if (memoryTtl != null && (d == null || d.compareTo(memoryTtl) > 0)) {
            d = memoryTtl;
        }
        return d == null ? 0 : clock.getAsLong() + Math.max(1, d.toMillis());
    }

    private Mem liveMem(String key) {
        Mem m = memory.get(key);
        if (m != null && m.expiresAt() != 0 && m.expiresAt() <= clock.getAsLong()) {
            memory.remove(key);
            return null;
        }
        return m;
    }

    private void putMem(String key, String value, long expiresAt) {
        memory.remove(key);
        memory.put(key, new Mem(value, expiresAt));
        if (memory.size() > MAX_ENTRIES) {
            var it = memory.entrySet().iterator();
            it.next();
            it.remove();
        }
    }

    /** The local value only (no store). */
    public synchronized Optional<String> getLocal(String key) {
        Mem m = liveMem(key);
        return m == null ? Optional.empty() : Optional.of(m.value());
    }

    public synchronized void setLocal(String key, String value, Duration ttl) {
        putMem(key, value, expiry(ttl));
    }

    // ---- reads ----

    public Optional<String> get(String key) {
        Optional<String> local = getLocal(key);
        if (local.isPresent() || store == null) {
            return local;
        }
        try {
            Optional<String> remote = store.get(key);
            remote.ifPresent(v -> setLocal(key, v, null));
            return remote;
        } catch (SharedStoreException e) {
            return Optional.empty();
        }
    }

    /**
     * Values of {@code keys} that exist: memory first, then one store read for the keys memory missed and that were not asked
     * within the throttle. A failed store read rolls the throttle back so the next call retries.
     */
    public Map<String, String> getMany(List<String> keys) {
        Map<String, String> out = new HashMap<>();
        List<String> ask = new ArrayList<>();
        Map<String, Long> previous = new HashMap<>();
        synchronized (this) {
            long now = clock.getAsLong();
            for (String k : keys) {
                Mem m = liveMem(k);
                if (m != null) {
                    out.put(k, m.value());
                } else if (store != null) {
                    Long last = lastStoreRead.get(k);
                    if (last == null || now - last >= readThrottleMs) {
                        ask.add(k);
                        previous.put(k, last);
                        lastStoreRead.remove(k);
                        lastStoreRead.put(k, now);
                    }
                }
            }
            while (lastStoreRead.size() > MAX_ENTRIES) {
                var it = lastStoreRead.keySet().iterator();
                it.next();
                it.remove();
            }
        }
        if (ask.isEmpty()) {
            return out;
        }
        try {
            Map<String, String> got = store.getMany(ask);
            got.forEach((k, v) -> {
                setLocal(k, v, null);
                out.put(k, v);
            });
        } catch (SharedStoreException e) {
            synchronized (this) {
                previous.forEach((k, last) -> {
                    if (last == null) {
                        lastStoreRead.remove(k);
                    } else {
                        lastStoreRead.put(k, last);
                    }
                });
            }
        }
        return out;
    }

    // ---- writes ----

    /** Memory first, then the store; a store failure is logged by the guard and ignored. */
    public void set(String key, String value, Duration ttl) {
        setLocal(key, value, ttl);
        if (store != null) {
            try {
                store.set(key, value, ttl);
            } catch (SharedStoreException ignored) {
                // local state stays correct for this instance
            }
        }
    }

    public void delete(String key) {
        synchronized (this) {
            memory.remove(key);
        }
        if (store != null) {
            try {
                store.delete(key);
            } catch (SharedStoreException ignored) {
                // nothing else to do
            }
        }
    }

    // ---- counters ----

    private static String fmt(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
    }

    private double addLocal(String key, double delta, Duration ttl) {
        Mem m = liveMem(key);
        double total = (m == null ? 0 : Double.parseDouble(m.value())) + delta;
        putMem(key, fmt(total), m != null && m.expiresAt() != 0 ? m.expiresAt() : expiryOfWindow(ttl));
        return total;
    }

    /** A counter window lives in memory as long as in the store (not capped by the memory ttl). */
    private long expiryOfWindow(Duration ttl) {
        return ttl == null ? 0 : clock.getAsLong() + Math.max(1, ttl.toMillis());
    }

    /** Local increment, then the store increment whose total replaces the local one; store failure keeps the local total. */
    public double increment(String key, double delta, Duration ttl) {
        double local;
        synchronized (this) {
            local = addLocal(key, delta, ttl);
        }
        if (store == null) {
            return local;
        }
        try {
            double total = store.increment(key, delta, ttl);
            synchronized (this) {
                putMem(key, fmt(total), expiryOfWindow(ttl));
            }
            return total;
        } catch (SharedStoreException e) {
            return local;
        }
    }

    /** Local increment now, the store later in {@link #flush()}. Returns the local total. */
    public synchronized double queueIncrement(String key, double delta, Duration ttl) {
        double total = addLocal(key, delta, ttl);
        if (store != null) {
            queue.merge(key, new Pending(delta, ttl), (a, b) -> new Pending(a.delta() + b.delta(), b.ttl()));
        }
        return total;
    }

    /** Pushes the queued deltas and merges the store totals back. Returns false when the store failed (deltas are kept). */
    public boolean flush() {
        if (store == null) {
            return true;
        }
        Map<String, Pending> batch;
        Map<String, Double> before = new HashMap<>();
        synchronized (this) {
            if (queue.isEmpty()) {
                return true;
            }
            batch = new HashMap<>(queue);
            queue.clear();
            batch.keySet().forEach(k -> before.put(k, localNumber(k)));
        }
        Map<String, Double> totals = new HashMap<>();
        for (var e : batch.entrySet()) {
            try {
                totals.put(e.getKey(), store.increment(e.getKey(), e.getValue().delta(), e.getValue().ttl()));
            } catch (SharedStoreException ex) {
                synchronized (this) { // keep what was not pushed
                    batch.entrySet().stream().filter(x -> !totals.containsKey(x.getKey()))
                            .forEach(x -> queue.merge(x.getKey(), x.getValue(),
                                    (a, b) -> new Pending(a.delta() + b.delta(), b.ttl())));
                }
                return false;
            }
        }
        synchronized (this) {
            for (var e : totals.entrySet()) {
                double after = localNumber(e.getKey());
                double delta = after - before.get(e.getKey());
                if (after <= e.getValue()) {
                    Mem m = liveMem(e.getKey());
                    putMem(e.getKey(), fmt(e.getValue() + delta),
                            m != null && m.expiresAt() != 0 ? m.expiresAt() : expiryOfWindow(batch.get(e.getKey()).ttl()));
                }
            }
        }
        return true;
    }

    private double localNumber(String key) {
        Mem m = liveMem(key);
        return m == null ? 0 : Double.parseDouble(m.value());
    }

    /** Local counter value without asking the store; 0 when absent. */
    public synchronized double localNumberOf(String key) {
        return localNumber(key);
    }

    /** Starts the periodic {@link #flush()} (LiteLLM {@code DEFAULT_REDIS_SYNC_INTERVAL}). */
    public synchronized void startFlushing(Duration interval) {
        if (store == null || flusher != null) {
            return;
        }
        flusher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llmate-store-flush");
            t.setDaemon(true);
            return t;
        });
        flusher.scheduleWithFixedDelay(() -> {
            try {
                flush();
            } catch (RuntimeException e) {
                log.warn("LLMate store flush failed: {}", e.toString());
            }
        }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        ScheduledExecutorService f;
        synchronized (this) {
            f = flusher;
            flusher = null;
        }
        if (f != null) {
            f.shutdownNow();
        }
        flush();
    }
}
