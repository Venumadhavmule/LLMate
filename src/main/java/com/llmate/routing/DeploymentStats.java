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
    /** Per key: {moving average, time of the last sample}. */
    private final Map<String, double[]> latency = new ConcurrentHashMap<>();
    private volatile long latencyTtlMs;
    /** Bounded window of the last samples per key ({ms, time}); used instead of the moving average when {@link #maxSamples} > 0. */
    private final Map<String, ArrayDeque<double[]>> samples = new ConcurrentHashMap<>();
    private volatile int maxSamples;

    /** Per-minute counters shared with the other instances (LiteLLM {@code global_router:...:rpm|tpm:HH-MM}); null = local only. */
    private volatile com.llmate.store.TieredCache shared;

    /**
     * Counts requests and tokens fleet-wide: every {@code begin} / token count also goes to a UTC-minute counter in the
     * store (pushed every {@code syncInterval}), and {@link #requestsLastMinute} / {@link #tokensLastMinute} answer the larger
     * of this instance's rolling minute and the fleet's current minute, so limits and the usage-based strategy see every
     * instance's traffic. A store failure leaves the local counts untouched.
     */
    public void useSharedStore(com.llmate.store.SharedStore store, java.time.Duration syncInterval,
                               java.time.Duration readThrottle) {
        com.llmate.store.TieredCache old = shared;
        if (store == null) {
            shared = null;
        } else {
            var c = new com.llmate.store.TieredCache(store, java.time.Duration.ofSeconds(5), readThrottle, clock);
            c.startFlushing(syncInterval);
            shared = c;
        }
        if (old != null) {
            old.close();
        }
    }

    /** Pushes the queued counters now (normally done every sync interval). */
    public boolean flushShared() {
        com.llmate.store.TieredCache sh = shared;
        return sh == null || sh.flush();
    }

    private static final java.time.Duration MINUTE_TTL = java.time.Duration.ofSeconds(60);

    /** {@code global_router:{id}:{model}:{kind}:{HH-MM}} for the key {@code id/model} and the current UTC minute. */
    String usageKey(String key, String kind) {
        int slash = key.indexOf('/');
        String id = slash < 0 ? key : key.substring(0, slash);
        String model = slash < 0 ? "None" : key.substring(slash + 1);
        java.time.LocalTime t = java.time.Instant.ofEpochMilli(clock.getAsLong()).atZone(java.time.ZoneOffset.UTC).toLocalTime();
        return String.format("global_router:%s:%s:%s:%02d-%02d", id, model, kind, t.getHour(), t.getMinute());
    }

    private void share(String key, String kind, double n) {
        com.llmate.store.TieredCache sh = shared;
        if (sh != null && n != 0) {
            sh.queueIncrement(usageKey(key, kind), n, MINUTE_TTL);
        }
    }

    private long fleet(String key, String kind) {
        com.llmate.store.TieredCache sh = shared;
        if (sh == null) {
            return 0;
        }
        String k = usageKey(key, kind);
        String v = sh.getMany(java.util.List.of(k)).get(k);
        try {
            return v == null ? 0 : (long) Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public DeploymentStats() {
        this(System::currentTimeMillis);
    }

    public DeploymentStats(LongSupplier clockMillis) {
        this.clock = clockMillis;
    }

    private volatile Runnable onEnd = () -> { };

    /** Called after every {@link #end}: lets a wait line re-check without polling. */
    public void onEnd(Runnable r) {
        this.onEnd = r == null ? () -> { } : r;
    }

    public void begin(String key) {
        record(requests, key, 1);
        addDailyRequest(key);
        share(key, "rpm", 1);
        inFlight.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    /** Ends one request; {@code latencyMillis < 0} records no sample (failed calls do not skew the average). */
    public void end(String key, long latencyMillis) {
        AtomicInteger n = inFlight.get(key);
        if (n != null) {
            n.updateAndGet(v -> Math.max(0, v - 1));
        }
        if (latencyMillis >= 0) {
            long now = clock.getAsLong();
            int max = maxSamples;
            if (max > 0) {
                samples.compute(key, (k, q) -> {
                    ArrayDeque<double[]> w = q == null ? new ArrayDeque<>() : q;
                    w.addLast(new double[] { latencyMillis, now });
                    while (w.size() > max) {
                        w.pollFirst();
                    }
                    return w;
                });
            } else {
                latency.compute(key, (k, cur) -> cur == null ? new double[] { latencyMillis, now }
                        : new double[] { ALPHA * latencyMillis + (1 - ALPHA) * cur[0], now });
            }
        }
        onEnd.run();
    }

    /** Adds tokens used by a finished call to the per-minute total of the deployment. */
    public void addTokens(String key, int n) {
        if (n > 0) {
            record(tokens, key, n);
            share(key, "tpm", n);
        }
    }

    /**
     * A claim of {@code n} estimated tokens on the minute's budget, taken before a call so concurrent calls see it
     * (LiteLLM {@code enforce_model_rate_limits}). {@link #settle} replaces it with the real usage; settling with 0 refunds it.
     */
    public final class Reservation {
        private final ArrayDeque<long[]> queue;
        private final long[] entry;
        private final String key;
        private boolean settled;

        private Reservation(String key, ArrayDeque<long[]> queue, long[] entry) {
            this.key = key;
            this.queue = queue;
            this.entry = entry;
        }

        /** Keeps the estimate as the actual count (a success that reported no usage); only the first call counts. */
        public void keep() {
            synchronized (queue) {
                settled = true;
            }
        }

        /** Replaces the estimate by {@code actualTokens}; only the first call counts. */
        public void settle(long actualTokens) {
            synchronized (queue) {
                if (!settled) {
                    settled = true;
                    long before = entry[1];
                    entry[1] = Math.max(0, actualTokens);
                    share(key, "tpm", entry[1] - before);
                }
            }
        }
    }

    /** Reserves {@code estimatedTokens} (> 0) on {@code key}'s minute budget. */
    public Reservation reserveTokens(String key, long estimatedTokens) {
        ArrayDeque<long[]> q = tokens.computeIfAbsent(key, k -> new ArrayDeque<>());
        long[] e = { clock.getAsLong(), Math.max(0, estimatedTokens) };
        synchronized (q) {
            q.addLast(e);
        }
        share(key, "tpm", e[1]);
        return new Reservation(key, q, e);
    }

    private final Map<String, ArrayDeque<long[]>> inTokens = new ConcurrentHashMap<>();
    private final Map<String, ArrayDeque<long[]>> outTokens = new ConcurrentHashMap<>();
    /** key to {day index, requests, tokens} of the current day window. */
    private final Map<String, long[]> daily = new ConcurrentHashMap<>();
    private volatile long dailyResetOffsetMs;

    /** The daily window starts at this UTC time of day (LiteLLM {@code daily_reset_time}); default midnight. */
    public void setDailyResetOffset(java.time.Duration offset) {
        this.dailyResetOffsetMs = offset == null ? 0 : offset.toMillis();
    }

    private long[] today(String key) {
        long day = Math.floorDiv(clock.getAsLong() - dailyResetOffsetMs, 86_400_000L);
        return daily.compute(key, (k, cur) -> cur == null || cur[0] != day ? new long[] { day, 0, 0 } : cur);
    }

    /** Counts one request in the daily window of {@code key} (rpd). */
    public void addDailyRequest(String key) {
        synchronized (daily) {
            today(key)[1]++;
        }
    }

    /**
     * Records the input (prompt minus cached tokens, LiteLLM itpm) and output tokens of a finished call in the minute
     * windows, and the total in the daily window (tpd).
     */
    public void addUsage(String key, com.llmate.model.LlmUsage u) {
        if (u == null) {
            return;
        }
        long in = Math.max(0, u.getPromptTokens() - u.getCachedTokens());
        if (in > 0) {
            record(inTokens, key, in);
        }
        if (u.getCompletionTokens() > 0) {
            record(outTokens, key, u.getCompletionTokens());
        }
        if (u.getTotalTokens() > 0) {
            synchronized (daily) {
                today(key)[2] += u.getTotalTokens();
            }
        }
    }

    public long inputTokensLastMinute(String key) {
        return sum(inTokens, key);
    }

    public long outputTokensLastMinute(String key) {
        return sum(outTokens, key);
    }

    public long requestsToday(String key) {
        synchronized (daily) {
            return today(key)[1];
        }
    }

    public long tokensToday(String key) {
        synchronized (daily) {
            return today(key)[2];
        }
    }

    public int requestsLastMinute(String key) {
        return (int) Math.max(sum(requests, key), fleet(key, "rpm"));
    }

    public long tokensLastMinute(String key) {
        return Math.max(sum(tokens, key), fleet(key, "tpm"));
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

    /**
     * Latency sample of a blocking call, per 1000 completion tokens when {@code perToken} and the call produced any
     * (LiteLLM divides by completion tokens so a long answer is not mistaken for a slow deployment); else the raw ms.
     */
    public static long latencySample(long millis, long completionTokens, boolean perToken) {
        return perToken && completionTokens > 0 ? millis * 1000 / completionTokens : millis;
    }

    /** Samples older than this no longer count (LiteLLM {@code ttl}); 0 = they never expire. */
    public void setLatencyTtl(java.time.Duration ttl) {
        this.latencyTtlMs = ttl == null ? 0 : ttl.toMillis();
    }

    /**
     * Keeps the last {@code n} latency samples per key and averages them instead of the moving average
     * (LiteLLM {@code max_latency_list_size}); 0 = the moving average (default).
     */
    public void setMaxSamples(int n) {
        this.maxSamples = Math.max(0, n);
        if (n <= 0) {
            samples.clear();
        }
    }

    /** Moving-average latency in ms, or -1 without a sample (or when the last one is older than the ttl). */
    public double latency(String key) {
        int max = maxSamples;
        if (max > 0) {
            ArrayDeque<double[]> w = samples.get(key);
            if (w == null) {
                return -1;
            }
            synchronized (w) {
                if (w.isEmpty() || (latencyTtlMs > 0 && clock.getAsLong() - (long) w.peekLast()[1] > latencyTtlMs)) {
                    return -1;
                }
                double sum = 0;
                for (double[] x : w) {
                    sum += x[0];
                }
                return sum / w.size();
            }
        }
        double[] v = latency.get(key);
        if (v == null || (latencyTtlMs > 0 && clock.getAsLong() - (long) v[1] > latencyTtlMs)) {
            return -1;
        }
        return v[0];
    }
}
