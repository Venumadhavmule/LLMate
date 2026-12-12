package com.llmate.cache;

import com.llmate.model.LlmChatResponse;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Brute-force in-memory {@link SemanticCache}: a bounded queue of entries per scope (oldest evicted), cosine similarity
 * against every live entry. Enough for small setups and tests; scopes are themselves bounded (least recently used out).
 */
public class InMemorySemanticCache implements SemanticCache {

    private record Slot(float[] vector, double norm, LlmChatResponse response, long expiresAtMs) { }

    private static final int MAX_SCOPES = 1000;

    private final int maxEntries;
    private final LongSupplier nowMs;
    private final Map<String, ArrayDeque<Slot>> scopes = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ArrayDeque<Slot>> eldest) {
            return size() > MAX_SCOPES;
        }
    };

    public InMemorySemanticCache(int maxEntries, LongSupplier nowMs) {
        this.maxEntries = Math.max(1, maxEntries);
        this.nowMs = nowMs;
    }

    @Override
    public synchronized Optional<Hit> lookup(String scope, float[] v, double threshold) {
        ArrayDeque<Slot> q = scopes.get(scope);
        if (q == null) {
            return Optional.empty();
        }
        long now = nowMs.getAsLong();
        double nv = norm(v);
        Slot best = null;
        double bestSim = -2;
        for (Iterator<Slot> it = q.iterator(); it.hasNext(); ) {
            Slot e = it.next();
            if (now >= e.expiresAtMs()) {
                it.remove();
                continue;
            }
            if (e.vector().length != v.length || e.norm() == 0 || nv == 0) {
                continue;
            }
            double sim = dot(e.vector(), v) / (e.norm() * nv);
            if (sim > bestSim) {
                bestSim = sim;
                best = e;
            }
        }
        if (best == null || bestSim < threshold) {
            return Optional.empty();
        }
        return Optional.of(new Hit(best.response().copy(), bestSim));
    }

    @Override
    public synchronized void store(String scope, float[] v, LlmChatResponse response, Duration ttl) {
        ArrayDeque<Slot> q = scopes.computeIfAbsent(scope, k -> new ArrayDeque<>());
        q.addLast(new Slot(v.clone(), norm(v), response.copy(), nowMs.getAsLong() + ttl.toMillis()));
        while (q.size() > maxEntries) {
            q.removeFirst();
        }
    }

    @Override
    public synchronized int size() {
        return scopes.values().stream().mapToInt(ArrayDeque::size).sum();
    }

    private static double dot(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            s += (double) a[i] * b[i];
        }
        return s;
    }

    private static double norm(float[] a) {
        return Math.sqrt(dot(a, a));
    }
}
