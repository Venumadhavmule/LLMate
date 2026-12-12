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
    /** The store itself, for the fleet-wide hard check of {@link #tryBegin}; null = local only. */
    private volatile com.llmate.store.SharedStore hardStore;
    /** The store holding the fleet's in-flight counters (least-busy); null = local only. */
    private volatile com.llmate.store.SharedStore inFlightStore;
    private static final java.time.Duration IN_FLIGHT_TTL = java.time.Duration.ofHours(1);

    /** LiteLLM {@code {group}_request_count:{id}}: the in-flight counter of a deployment key on the store. */
    static String inFlightKey(String key) {
        return "deployment_request_count:" + key;
    }

    /**
     * Counts requests and tokens fleet-wide: every {@code begin} / token count also goes to a UTC-minute counter in the
     * store (pushed every {@code syncInterval}), and {@link #requestsLastMinute} / {@link #tokensLastMinute} answer the larger
     * of this instance's rolling minute and the fleet's current minute, so limits and the usage-based strategy see every
     * instance's traffic. A store failure leaves the local counts untouched.
     */
    public void useSharedStore(com.llmate.store.SharedStore store, java.time.Duration syncInterval,
                               java.time.Duration readThrottle) {
        com.llmate.store.TieredCache old = shared;
        hardStore = store;
        inFlightStore = store;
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

    /**
     * Daily counters (rpd, tpd) are keyed by the UTC date of the window (LiteLLM {@code YYYY-MM-DD}) and live until the
     * window resets; minute counters (rpm, tpm, itpm, otpm) by {@code HH-MM} for {@link #MINUTE_TTL}.
     */
    static boolean isDailyKind(String kind) {
        return "rpd".equals(kind) || "tpd".equals(kind);
    }

    /** {@code global_router:{id}:{model}:{kind}:{YYYY-MM-DD}} for the daily window of {@code key} (rpd / tpd). */
    String dailyUsageKey(String key, String kind) {
        int slash = key.indexOf('/');
        String id = slash < 0 ? key : key.substring(0, slash);
        String model = slash < 0 ? "None" : key.substring(slash + 1);
        long start = Math.floorDiv(clock.getAsLong() - dailyResetOffsetMs, 86_400_000L) * 86_400_000L + dailyResetOffsetMs;
        return String.format("global_router:%s:%s:%s:%s", id, model, kind,
                java.time.Instant.ofEpochMilli(start).atZone(java.time.ZoneOffset.UTC).toLocalDate());
    }

    /** Time left until the daily window resets (the TTL of the daily counters). */
    java.time.Duration untilDailyReset() {
        long left = 86_400_000L - Math.floorMod(clock.getAsLong() - dailyResetOffsetMs, 86_400_000L);
        return java.time.Duration.ofMillis(left);
    }

    private String sharedKey(String key, String kind) {
        return isDailyKind(kind) ? dailyUsageKey(key, kind) : usageKey(key, kind);
    }

    /** Keys whose daily counters are shared: only deployments with an rpd / tpd cap (no store traffic otherwise). */
    private final java.util.Set<String> dailyTracked = ConcurrentHashMap.newKeySet();

    public void trackDaily(String key) {
        dailyTracked.add(key);
    }

    private void share(String key, String kind, double n) {
        com.llmate.store.TieredCache sh = shared;
        if (sh != null && n != 0 && (!isDailyKind(kind) || dailyTracked.contains(key))) {
            sh.queueIncrement(sharedKey(key, kind), n, isDailyKind(kind) ? untilDailyReset() : MINUTE_TTL);
        }
    }

    private long fleet(String key, String kind) {
        com.llmate.store.TieredCache sh = shared;
        if (sh == null) {
            return 0;
        }
        String k = sharedKey(key, kind);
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
        begin(key, true);
    }

    /** {@code shareRpm} false when the store already counted this request (the hard check of {@link #tryBegin}). */
    private void begin(String key, boolean shareRpm) {
        record(requests, key, 1);
        addDailyRequest(key);
        share(key, "rpd", 1);
        if (shareRpm) {
            share(key, "rpm", 1);
        }
        inFlight.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        storeInFlight(key, 1);
    }

    /** Moves the fleet's in-flight counter by {@code delta}; a store failure leaves the local count as the answer. */
    private void storeInFlight(String key, int delta) {
        com.llmate.store.SharedStore st = inFlightStore;
        if (st != null) {
            try {
                st.incrementWithFloor(inFlightKey(key), delta, IN_FLIGHT_TTL);
            } catch (RuntimeException store) {
                // store unavailable: the local count stands
            }
        }
    }

    /** Ends one request; {@code latencyMillis < 0} records no sample (failed calls do not skew the average). */
    public void end(String key, long latencyMillis) {
        AtomicInteger n = inFlight.get(key);
        if (n != null) {
            n.updateAndGet(v -> Math.max(0, v - 1));
        }
        storeInFlight(key, -1);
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
     * A claim of {@code n} estimated tokens on a minute window ({@code kind} tpm / itpm / otpm), taken before a call so
     * concurrent calls see it (LiteLLM {@code enforce_model_rate_limits}). {@link #settle} replaces it with the real
     * usage; settling with 0 refunds it.
     */
    public final class Reservation {
        private final String kind;
        private final ArrayDeque<long[]> queue;
        private final long[] entry;
        private final String key;
        private boolean settled;

        private Reservation(String kind, String key, ArrayDeque<long[]> queue, long[] entry) {
            this.kind = kind;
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
                    share(key, kind, entry[1] - before);
                }
            }
        }
    }

    /** Outcome of {@link #tryBegin}: accepted, with the token claims of the windows that have a cap (else null). */
    public record Admission(boolean accepted, Reservation reservation, TokenClaim claim) { }

    /**
     * The input and output token claims of one attempt. Settled with the call's usage instead of recording it, so the
     * minute windows count each token once; refunded (0) when the call fails.
     */
    public final class TokenClaim {
        private final Reservation input;
        private final Reservation output;

        private TokenClaim(Reservation input, Reservation output) {
            this.input = input;
            this.output = output;
        }

        /** Settles with the real usage (input net of cached tokens, output = completion tokens); null = keep the estimates. */
        public void settle(com.llmate.model.LlmUsage u) {
            if (u == null) {
                keepEstimates();
                return;
            }
            if (input != null) {
                input.settle(Math.max(0, u.getPromptTokens() - u.getCachedTokens()));
            }
            if (output != null) {
                output.settle(u.getCompletionTokens());
            }
        }

        public void refund() {
            if (input != null) {
                input.settle(0);
            }
            if (output != null) {
                output.settle(0);
            }
        }

        private void keepEstimates() {
            if (input != null) {
                input.keep();
            }
            if (output != null) {
                output.keep();
            }
        }
    }

    /** Time left in the current UTC minute: when the per-minute windows (keys {@code HH-MM}) reset. */
    public java.time.Duration untilMinuteReset() {
        return java.time.Duration.ofMillis(WINDOW_MS - Math.floorMod(clock.getAsLong(), WINDOW_MS));
    }

    private final Map<String, Object> admitLocks = new ConcurrentHashMap<>();

    /** Caps of one attempt: a value of 0 is not checked. */
    public record Caps(int rpm, int tpm, int itpm, int otpm) {
        public static final Caps NONE = new Caps(0, 0, 0, 0);
    }

    /** As {@link #tryBegin(String, Caps, long, long, long)} with the windows of {@code rpmLimit} / {@code tpmLimit} only. */
    public Admission tryBegin(String key, long estimatedTokens, int rpmLimit, int tpmLimit) {
        return tryBegin(key, new Caps(rpmLimit, tpmLimit, 0, 0), estimatedTokens, 0, 0);
    }

    /**
     * Atomically checks the request window (counting this request), the token window (counting {@code total}), and the
     * input / output windows (counting {@code input} / {@code output}) of {@code key}; when all have room, records the
     * request (as {@link #begin}) and the claims. A refusal records nothing. A limit of 0 is not checked.
     * LiteLLM {@code enforce_model_rate_limits}: the check and the reservation cannot interleave with another call.
     * With a shared store the windows are also checked fleet-wide by its conditional increment ({@code incrementIfBelow});
     * a store failure leaves the local decision in force.
     */
    public Admission tryBegin(String key, Caps caps, long total, long input, long output) {
        Object lock = admitLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            long tot = Math.max(0, total);
            long in = Math.max(0, input);
            long out = Math.max(0, output);
            if ((caps.rpm() > 0 && sum(requests, key) + 1 > caps.rpm())
                    || (caps.tpm() > 0 && sum(tokens, key) + tot > caps.tpm())
                    || (caps.itpm() > 0 && sum(inTokens, key) + in > caps.itpm())
                    || (caps.otpm() > 0 && sum(outTokens, key) + out > caps.otpm())) {
                return new Admission(false, null, null);
            }
            // fleet-wide: each counter taken with its conditional increment; a refusal undoes the ones already taken
            java.util.List<String[]> taken = new java.util.ArrayList<>();
            boolean[] inStore = new boolean[4];
            String[] kinds = { "rpm", "tpm", "itpm", "otpm" };
            long[] amounts = { 1, tot, in, out };
            long[] limits = { caps.rpm(), caps.tpm(), caps.itpm(), caps.otpm() };
            com.llmate.store.SharedStore hard = hardStore;
            for (int i = 0; hard != null && i < kinds.length; i++) {
                if (limits[i] <= 0 || (amounts[i] <= 0 && i > 0)) {
                    continue;
                }
                String k = usageKey(key, kinds[i]);
                try {
                    if (!hard.incrementIfBelow(k, amounts[i], limits[i], MINUTE_TTL).accepted()) {
                        for (int j = 0; j < i; j++) {
                            if (inStore[j]) {
                                hard.increment(usageKey(key, kinds[j]), -amounts[j], MINUTE_TTL);
                            }
                        }
                        return new Admission(false, null, null);
                    }
                    inStore[i] = true;
                } catch (RuntimeException store) {
                    // store unavailable: the local decision stands for this window
                }
            }
            begin(key, !inStore[0]);
            Reservation tpm = caps.tpm() > 0 ? reserve("tpm", tokens, key, tot, !inStore[1]) : null;
            TokenClaim claim = caps.itpm() > 0 || caps.otpm() > 0
                    ? new TokenClaim(caps.itpm() > 0 ? reserve("itpm", inTokens, key, in, !inStore[2]) : null,
                            caps.otpm() > 0 ? reserve("otpm", outTokens, key, out, !inStore[3]) : null)
                    : null;
            return new Admission(true, tpm, claim);
        }
    }

    /** Reserves {@code estimatedTokens} (> 0) on {@code key}'s minute budget. */
    public Reservation reserveTokens(String key, long estimatedTokens) {
        return reserveTokens(key, estimatedTokens, true);
    }

    /** {@code shareTpm} false when the store already counted the claim (see {@link #tryBegin}). */
    private Reservation reserveTokens(String key, long estimatedTokens, boolean shareTpm) {
        return reserve("tpm", tokens, key, estimatedTokens, shareTpm);
    }

    private Reservation reserve(String kind, Map<String, ArrayDeque<long[]>> m, String key, long n, boolean share) {
        ArrayDeque<long[]> q = m.computeIfAbsent(key, k -> new ArrayDeque<>());
        long[] e = { clock.getAsLong(), Math.max(0, n) };
        synchronized (q) {
            q.addLast(e);
        }
        if (share) {
            share(key, kind, e[1]);
        }
        return new Reservation(kind, key, q, e);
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
            share(key, "itpm", in);
        }
        if (u.getCompletionTokens() > 0) {
            record(outTokens, key, u.getCompletionTokens());
            share(key, "otpm", u.getCompletionTokens());
        }
        addDaily(key, u);
    }

    /**
     * Settles a call that was admitted with {@code claim}: its claims take the real usage (no second record), the daily
     * window counts it. Without a claim, as {@link #addUsage}.
     */
    public void settleUsage(String key, TokenClaim claim, com.llmate.model.LlmUsage u) {
        if (claim == null) {
            addUsage(key, u);
            return;
        }
        if (u != null) {
            addDaily(key, u);
        }
        claim.settle(u);
    }

    private void addDaily(String key, com.llmate.model.LlmUsage u) {
        if (u.getTotalTokens() > 0) {
            synchronized (daily) {
                today(key)[2] += u.getTotalTokens();
            }
            share(key, "tpd", u.getTotalTokens());
        }
    }

    public long inputTokensLastMinute(String key) {
        return Math.max(sum(inTokens, key), fleet(key, "itpm"));
    }

    /** Output tokens of the minute, the larger of this instance and the fleet (LiteLLM otpm). */
    public long outputTokensLastMinute(String key) {
        return Math.max(sum(outTokens, key), fleet(key, "otpm"));
    }

    /** Requests of the UTC day window, the larger of this instance and the fleet (LiteLLM rpd). */
    public long requestsToday(String key) {
        long local;
        synchronized (daily) {
            local = today(key)[1];
        }
        return Math.max(local, fleet(key, "rpd"));
    }

    /** Tokens of the UTC day window, the larger of this instance and the fleet (LiteLLM tpd). */
    public long tokensToday(String key) {
        long local;
        synchronized (daily) {
            local = today(key)[2];
        }
        return Math.max(local, fleet(key, "tpd"));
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

    /** In-flight requests of a key: this instance's count, or the fleet's when the store holds more (least-busy). */
    public int inFlight(String key) {
        AtomicInteger n = inFlight.get(key);
        int local = n == null ? 0 : n.get();
        com.llmate.store.SharedStore st = inFlightStore;
        if (st == null) {
            return local;
        }
        try {
            return (int) Math.max(local, st.get(inFlightKey(key)).map(v -> (long) Double.parseDouble(v)).orElse(0L));
        } catch (RuntimeException ex) {
            return local;
        }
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
