package com.llmate.routing;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Live load of each deployment key ({@code id/model}): in-flight requests and a moving-average latency. */
public final class DeploymentStats {

    private static final double ALPHA = 0.3;

    private static final long WINDOW_MS = 60_000;

    private final LongSupplier clock;
    /** Per key: timestamps of requests and (timestamp, tokens) pairs of the last minute. */
    private final Map<String, ArrayDeque<long[]>> requests = new ConcurrentHashMap<>();
    private final Map<String, ArrayDeque<long[]>> tokens = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    private final Map<String, double[]> latency = new ConcurrentHashMap<>();

    public DeploymentStats() {
        this(System::currentTimeMillis);
    }

    public DeploymentStats(LongSupplier clockMillis) {
        this.clock = clockMillis;
    }

    public void begin(String key) {
        record(requests, key, 1);
        inFlight.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    /** Ends one request; {@code latencyMillis < 0} records no sample (failed calls do not skew the average). */
    public void end(String key, long latencyMillis) {
        AtomicInteger n = inFlight.get(key);
        if (n != null) {
            n.updateAndGet(v -> Math.max(0, v - 1));
        }
        if (latencyMillis >= 0) {
            latency.compute(key, (k, cur) -> cur == null ? new double[] { latencyMillis }
                    : new double[] { ALPHA * latencyMillis + (1 - ALPHA) * cur[0] });
        }
    }

    /** Adds tokens used by a finished call to the per-minute total of the deployment. */
    public void addTokens(String key, int n) {
        if (n > 0) {
            record(tokens, key, n);
        }
    }

    public int requestsLastMinute(String key) {
        return (int) sum(requests, key);
    }

    public long tokensLastMinute(String key) {
        return sum(tokens, key);
    }

    private void record(Map<String, ArrayDeque<long[]>> m, String key, long v) {
        ArrayDeque<long[]> q = m.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(new long[] { clock.getAsLong(), v });
        }
    }

    private long sum(Map<String, ArrayDeque<long[]>> m, String key) {
        ArrayDeque<long[]> q = m.get(key);
        if (q == null) {
            return 0;
        }
        long cutoff = clock.getAsLong() - WINDOW_MS;
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst()[0] <= cutoff) {
                q.pollFirst();
            }
            long t = 0;
            for (long[] e : q) {
                t += e[1];
            }
            return t;
        }
    }

    public int inFlight(String key) {
        AtomicInteger n = inFlight.get(key);
        return n == null ? 0 : n.get();
    }

    /** Moving-average latency in ms, or -1 without a sample. */
    public double latency(String key) {
        double[] v = latency.get(key);
        return v == null ? -1 : v[0];
    }
}
