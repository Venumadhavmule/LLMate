package com.llmate.cache;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/** In-memory LRU response cache with per-entry ttl. */
public class InMemoryResponseCache<V> implements ResponseCache<V> {

    private record Slot<V>(V value, long storedAtMs, long expiresAtMs) { }

    private final Map<String, Slot<V>> map;
    private final LongSupplier nowMs;
    private final UnaryOperator<V> copier;

    public InMemoryResponseCache(int maxEntries, LongSupplier nowMs, UnaryOperator<V> copier) {
        this.copier = copier;
        int max = Math.max(1, maxEntries);
        this.nowMs = nowMs;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Slot<V>> eldest) {
                return size() > max;
            }
        };
    }

    @Override
    public synchronized Optional<V> get(String key, Duration maxAge) {
        Slot<V> e = map.get(key);
        if (e == null) {
            return Optional.empty();
        }
        long now = nowMs.getAsLong();
        if (now >= e.expiresAtMs()) {
            map.remove(key);
            return Optional.empty();
        }
        if (maxAge != null && now - e.storedAtMs() > maxAge.toMillis()) {
            return Optional.empty();
        }
        return Optional.of(copier.apply(e.value()));
    }

    @Override
    public synchronized void put(String key, V response, Duration ttl) {
        long now = nowMs.getAsLong();
        map.put(key, new Slot<>(copier.apply(response), now, now + ttl.toMillis()));
    }

    @Override
    public synchronized int size() {
        return map.size();
    }
}
