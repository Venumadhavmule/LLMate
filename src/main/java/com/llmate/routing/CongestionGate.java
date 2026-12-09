package com.llmate.routing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.store.SharedStore;

/**
 * Per-capacity admission once a provider reports overload (LiteLLM {@code router_utils/dynamic_queue.py},
 * {@code LocalQueueBackend}). A <b>healthy</b> capacity admits every attempt with no queue entry. A matching failure
 * (429 / 529) <b>congests</b> it: attempts then wait in priority order (lower first, FIFO within a priority) and one leased
 * probe at a time is admitted after a backoff (1 s, doubling on a failed probe up to 30 s, or the provider's retry-after if
 * longer). {@code requiredSuccesses} consecutive probe successes recover it into a finite <b>snapshot</b> of the waiters it
 * held, which claim admission strictly in that order while every later arrival waits; once the snapshot is claimed or
 * gone the capacity is healthy again. Another matching failure folds the unclaimed waiters back into the queue. A lease
 * that is not renewed expires. Calls are the steps of the LiteLLM backend: {@link #admit}, {@link #poll}, {@link #renew},
 * {@link #report}, {@link #abandon}; each is atomic. Not ported: the per-waiter readiness hook and the Redis variant.
 */
public final class CongestionGate {

    public record Settings(int requiredSuccesses, long initialBackoffMs, long maxBackoffMs, long leaseMs, int maxWaiting) {
        public static Settings defaults(int maxWaiting) {
            return new Settings(2, 1_000, 30_000, 10_000, maxWaiting);
        }
    }

    /** What a step answers. */
    public sealed interface Reply permits PassThrough, Probe, Released, Waiting, Gone, QueueFull {
    }

    /** The capacity is healthy: go. */
    public record PassThrough(long generation) implements Reply {
    }

    /** This waiter holds the probe lease: go, hold the lease with {@link #renew}, and {@link #report} the outcome. */
    public record Probe(long generation, long token) implements Reply {
    }

    /** The waiter was released from the recovery snapshot: go. */
    public record Released(long generation) implements Reply {
    }

    /** Keep waiting and poll again; {@code ahead} = places before it in the snapshot, {@code probeInMs} = time to the next probe when none is leased. */
    public record Waiting(Integer ahead, Long probeInMs) implements Reply {
    }

    /** The waiter is no longer queued (deadline passed or removed): a timeout. */
    public record Gone() implements Reply {
    }

    /** {@code maxWaiting} waiters already hold a place. */
    public record QueueFull() implements Reply {
    }

    /** Result of an attempt, reported after the provider call. */
    public record Outcome(Kind kind, long retryAfterMs) {
        public enum Kind { SUCCESS, MATCHING_FAILURE, OTHER_FAILURE }

        public static Outcome success() {
            return new Outcome(Kind.SUCCESS, 0);
        }

        public static Outcome matchingFailure(long retryAfterMs) {
            return new Outcome(Kind.MATCHING_FAILURE, retryAfterMs);
        }

        public static Outcome otherFailure() {
            return new Outcome(Kind.OTHER_FAILURE, 0);
        }
    }

    private record Waiter(String id, int priority, long seq, long deadlineMs) {
        static final Comparator<Waiter> ORDER = Comparator.comparingInt(Waiter::priority).thenComparingLong(Waiter::seq);
    }

    private record Lease(Waiter waiter, long token, long untilMs, boolean claimed) {
    }

    private record Capacity(boolean congested, long generation, int successes, long backoffMs, long nextProbeMs, long seq,
                            long tokens, Lease lease, List<Waiter> queue, List<Waiter> snapshot) {
        boolean healthy() {
            return !congested && snapshot.isEmpty();
        }

        Capacity with(boolean congested, long generation, int successes, long backoffMs, long nextProbeMs, long seq, long tokens,
                      Lease lease, List<Waiter> queue, List<Waiter> snapshot) {
            return new Capacity(congested, generation, successes, backoffMs, nextProbeMs, seq, tokens, lease, queue, snapshot);
        }

        Capacity withLease(Lease l) {
            return new Capacity(congested, generation, successes, backoffMs, nextProbeMs, seq, tokens, l, queue, snapshot);
        }

        Capacity withLists(List<Waiter> q, List<Waiter> s) {
            return new Capacity(congested, generation, successes, backoffMs, nextProbeMs, seq, tokens, lease, q, s);
        }
    }

    private final Settings settings;
    private final LongSupplier clockMs;
    private final Map<String, Capacity> capacities = new HashMap<>();
    /** Fleet-wide state (null = this process only): one JSON value per capacity, updated by compare-and-set. */
    private volatile SharedStore store;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final int CAS_ATTEMPTS = 8;
    /** Generations and tokens of a new capacity start past every forgotten one's, so a stale report never matches. */
    private long forgottenPast;

    public CongestionGate(Settings settings, LongSupplier clockMs) {
        this.settings = settings;
        this.clockMs = clockMs;
    }

    /**
     * Keeps the capacities' state on {@code store} (key {@code dynamic_queue:<capacity>}), so every instance of the fleet shares
     * one queue per deployment. Each step reads the state, computes the next one and writes it with
     * {@link SharedStore#compareAndSet}, retrying on a lost race; times are this process's wall clock (instances should be
     * time-synchronised). A store failure surfaces as an exception from the step: the caller goes on without the queue.
     */
    public void useSharedStore(SharedStore store) {
        this.store = store;
    }

    public long leaseMs() {
        return settings.leaseMs();
    }

    // ---- steps -----------------------------------------------------------

    /** A new attempt of {@code waiterId} on {@code capacity}, willing to wait {@code budgetMs} at most. */
    public synchronized Reply admit(String capacity, String waiterId, int priority, long budgetMs) {
        return step(capacity, (c, now) -> admit(c, now, waiterId, priority, budgetMs));
    }

    /** A queued waiter asks again. */
    public synchronized Reply poll(String capacity, String waiterId) {
        return step(capacity, (c, now) -> poll(c, now, waiterId));
    }

    /** Extends the lease of a claimed probe; false once it is lost. */
    public synchronized boolean renew(String capacity, String waiterId, long token) {
        boolean[] ok = {false};
        step(capacity, (c, now) -> {
            Capacity s = sweep(c, now);
            Lease l = s.lease();
            if (l == null || !l.claimed() || !l.waiter().id().equals(waiterId) || l.token() != token) {
                return new Result(s, null);
            }
            ok[0] = true;
            return new Result(s.withLease(new Lease(l.waiter(), l.token(), now + settings.leaseMs(), true)), null);
        });
        return ok[0];
    }

    /** The result of the call a grant allowed. A matching failure congests whoever reports it; other outcomes count only for the active probe. */
    public synchronized void report(String capacity, String waiterId, Reply grant, Outcome outcome) {
        step(capacity, (c, now) -> new Result(report(c, now, waiterId, grant, outcome), null));
    }

    /** The waiter leaves (done, failed, cancelled, timed out): its place and lease are released. */
    public synchronized void abandon(String capacity, String waiterId) {
        step(capacity, (c, now) -> {
            Capacity s = sweep(c, now);
            Lease l = s.lease();
            Capacity r = s.withLease(l != null && l.waiter().id().equals(waiterId) ? null : l)
                    .withLists(without(s.queue(), waiterId), without(s.snapshot(), waiterId));
            return new Result(grantProbe(r, now), null);
        });
    }

    /** Number of capacities currently kept (congested, probing or draining), for tests and gauges. */
    public synchronized int trackedCapacities() {
        SharedStore st = store;
        return st == null ? capacities.size() : st.scan("dynamic_queue:").size();
    }

    /** Waiters holding a place on {@code capacity}. */
    public synchronized int waiting(String capacity) {
        Capacity c = peek(capacity);
        return c == null ? 0 : waiting(c);
    }

    public synchronized boolean congested(String capacity) {
        Capacity c = peek(capacity);
        return c != null && c.congested();
    }

    /** The state of a capacity without changing it; null when idle or the store cannot be read. */
    private Capacity peek(String capacity) {
        SharedStore st = store;
        if (st == null) {
            return capacities.get(capacity);
        }
        try {
            return st.get(storeKey(capacity)).map(raw -> read(raw, 0)).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- machinery -------------------------------------------------------

    private record Result(Capacity capacity, Reply reply) {
    }

    private interface Step {
        Result run(Capacity c, long now);
    }

    private Reply step(String key, Step step) {
        SharedStore st = store;
        return st == null ? localStep(key, step) : sharedStep(st, key, step);
    }

    private Reply localStep(String key, Step step) {
        long now = clockMs.getAsLong();
        Capacity current = capacities.get(key);
        if (current == null) {
            current = new Capacity(false, forgottenPast, 0, 0, 0, 0, forgottenPast, null, List.of(), List.of());
        }
        Result r = step.run(current, now);
        Capacity u = r.capacity();
        if (idle(u)) {
            forgottenPast = Math.max(forgottenPast, Math.max(u.generation(), u.tokens()));
            capacities.remove(key);
        } else {
            capacities.put(key, u);
        }
        return r.reply();
    }

    private static boolean idle(Capacity u) {
        return u.healthy() && u.queue().isEmpty();
    }

    private static String storeKey(String capacity) {
        return "dynamic_queue:" + capacity;
    }

    private Capacity read(String raw, long now) {
        if (raw == null) {
            // generations and tokens start at the clock so a report still in flight for a forgotten grant never matches a new one
            return new Capacity(false, now, 0, 0, 0, 0, now, null, List.of(), List.of());
        }
        try {
            return JSON.readValue(raw, Capacity.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("dynamic queue state is unreadable: " + e.getOriginalMessage(), e);
        }
    }

    private Reply sharedStep(SharedStore st, String key, Step step) {
        String k = storeKey(key);
        for (int attempt = 0; attempt < CAS_ATTEMPTS; attempt++) {
            long now = clockMs.getAsLong();
            String raw = st.get(k).orElse(null);
            Result r = step.run(read(raw, now), now);
            Capacity u = r.capacity();
            boolean done;
            if (idle(u)) {
                done = raw == null || st.compareAndDelete(k, raw);
            } else {
                try {
                    done = st.compareAndSet(k, raw, JSON.writeValueAsString(u), STATE_TTL);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
            if (done) {
                return r.reply();
            }
        }
        throw new IllegalStateException("dynamic queue: lost the race " + CAS_ATTEMPTS + " times on " + key);
    }

    private static List<Waiter> without(List<Waiter> ws, String id) {
        List<Waiter> out = new ArrayList<>(ws.size());
        for (Waiter w : ws) {
            if (!w.id().equals(id)) {
                out.add(w);
            }
        }
        return List.copyOf(out);
    }

    private static List<Waiter> live(List<Waiter> ws, long now) {
        return ws.stream().filter(w -> w.deadlineMs() > now).toList();
    }

    private static List<Waiter> queued(List<Waiter> q, Waiter w) {
        List<Waiter> out = new ArrayList<>(q);
        int at = 0;
        while (at < out.size() && Waiter.ORDER.compare(out.get(at), w) <= 0) {
            at++;
        }
        out.add(at, w);
        return List.copyOf(out);
    }

    /** The queue with an unclaimed probe's waiter back in its place. */
    private static List<Waiter> unclaimedBack(Capacity c, long now) {
        Lease l = c.lease();
        if (l == null || l.claimed() || l.waiter().deadlineMs() <= now) {
            return c.queue();
        }
        return queued(c.queue(), l.waiter());
    }

    private static Capacity sweep(Capacity c, long now) {
        Lease l = c.lease();
        boolean expired = l != null && l.untilMs() <= now;
        boolean deadOwner = l != null && !l.claimed() && l.waiter().deadlineMs() <= now;
        Capacity kept = c;
        if (expired || deadOwner) {
            kept = c.withLists(unclaimedBack(c, now), c.snapshot()).withLease(null);
        }
        return kept.withLists(live(kept.queue(), now), live(kept.snapshot(), now));
    }

    private Capacity grantProbe(Capacity c, long now) {
        if (!c.congested() || c.lease() != null || now < c.nextProbeMs() || c.queue().isEmpty()) {
            return c;
        }
        long token = c.tokens() + 1;
        Waiter w = c.queue().get(0);
        return c.with(c.congested(), c.generation(), c.successes(), c.backoffMs(), c.nextProbeMs(), c.seq(), token,
                new Lease(w, token, now + settings.leaseMs(), false), c.queue().subList(1, c.queue().size()), c.snapshot());
    }

    private static int waiting(Capacity c) {
        boolean unclaimed = c.lease() != null && !c.lease().claimed();
        return c.queue().size() + c.snapshot().size() + (unclaimed ? 1 : 0);
    }

    private Result admit(Capacity c, long now, String waiterId, int priority, long budgetMs) {
        Capacity s = sweep(c, now);
        if (s.healthy()) {
            return new Result(s, new PassThrough(s.generation()));
        }
        if (budgetMs <= 0) {
            return new Result(s, new Gone());
        }
        if (waiting(s) >= settings.maxWaiting()) {
            return new Result(s, new QueueFull());
        }
        Waiter w = new Waiter(waiterId, priority, s.seq() + 1, now + budgetMs);
        Capacity q = s.with(s.congested(), s.generation(), s.successes(), s.backoffMs(), s.nextProbeMs(), w.seq(), s.tokens(),
                s.lease(), queued(s.queue(), w), s.snapshot());
        if (!q.congested()) {
            return new Result(q, new Waiting(q.snapshot().size(), null));
        }
        return settleCongested(grantProbe(q, now), now, waiterId);
    }

    private Result settleCongested(Capacity c, long now, String waiterId) {
        Lease l = c.lease();
        if (l != null && !l.claimed() && l.waiter().id().equals(waiterId)) {
            return new Result(c.withLease(new Lease(l.waiter(), l.token(), now + settings.leaseMs(), true)), new Probe(c.generation(), l.token()));
        }
        long probeIn = c.nextProbeMs() - now;
        boolean unleased = c.lease() == null && probeIn > 0;
        return new Result(c, new Waiting(null, unleased ? probeIn : null));
    }

    private Result poll(Capacity c, long now, String waiterId) {
        Capacity s = sweep(c, now);
        Lease l = s.lease();
        if (l != null && !l.claimed() && l.waiter().id().equals(waiterId)) {
            return settleCongested(s, now, waiterId);
        }
        int position = -1;
        for (int i = 0; i < s.snapshot().size(); i++) {
            if (s.snapshot().get(i).id().equals(waiterId)) {
                position = i;
                break;
            }
        }
        if (position == 0) {
            return new Result(s.withLists(s.queue(), without(s.snapshot(), waiterId)), new Released(s.generation()));
        }
        if (position > 0) {
            return new Result(s, new Waiting(position, null));
        }
        boolean inQueue = s.queue().stream().anyMatch(w -> w.id().equals(waiterId));
        if (!inQueue) {
            return new Result(s, new Gone());
        }
        if (s.healthy()) {
            return new Result(s.withLists(without(s.queue(), waiterId), s.snapshot()), new PassThrough(s.generation()));
        }
        if (!s.congested()) {
            return new Result(s, new Waiting(s.snapshot().size(), null));
        }
        return settleCongested(grantProbe(s, now), now, waiterId);
    }

    private Capacity congest(Capacity c, long now, long retryAfterMs, boolean failedProbe) {
        long backoff = !c.congested() ? settings.initialBackoffMs()
                : failedProbe ? Math.min(c.backoffMs() * 2, settings.maxBackoffMs()) : c.backoffMs();
        List<Waiter> merged = new ArrayList<>(unclaimedBack(c, now));
        merged.addAll(c.snapshot());
        merged.sort(Waiter.ORDER);
        return new Capacity(true, c.generation() + 1, 0, backoff, Math.max(c.nextProbeMs(), now + Math.max(backoff, retryAfterMs)),
                c.seq(), c.tokens(), null, List.copyOf(merged), List.of());
    }

    private Capacity recover(Capacity c) {
        return new Capacity(false, c.generation() + 1, 0, 0, 0, c.seq(), c.tokens(), null, List.of(), c.queue());
    }

    private Capacity report(Capacity c, long now, String waiterId, Reply grant, Outcome outcome) {
        Capacity s = sweep(c, now);
        Lease l = s.lease();
        boolean activeProbe = grant instanceof Probe p && l != null && l.claimed() && l.waiter().id().equals(waiterId)
                && l.token() == p.token() && s.generation() == p.generation();
        if (outcome.kind() == Outcome.Kind.MATCHING_FAILURE) {
            return congest(s, now, outcome.retryAfterMs(), activeProbe);
        }
        if (!activeProbe) {
            return s;
        }
        if (outcome.kind() == Outcome.Kind.OTHER_FAILURE) {
            Capacity cleared = new Capacity(s.congested(), s.generation(), 0, s.backoffMs(), s.nextProbeMs(), s.seq(), s.tokens(), null,
                    s.queue(), s.snapshot());
            return grantProbe(cleared, now);
        }
        Capacity credited = new Capacity(s.congested(), s.generation(), s.successes() + 1, s.backoffMs(), s.nextProbeMs(), s.seq(),
                s.tokens(), null, s.queue(), s.snapshot());
        return credited.successes() >= settings.requiredSuccesses() ? recover(credited) : grantProbe(credited, now);
    }
}
