package com.llmate.routing;

import java.util.Map;
import reactor.core.publisher.Mono;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Per model group wait line for requests whose every deployment is at a soft cap (LiteLLM {@code scheduler.py}).
 * Lower priority number first, then arrival order; only the head of a line may leave, so a low priority request never
 * overtakes. Waiters are woken by {@link #signal} (called when a request ends) instead of polling.
 */
public final class AdmissionQueue {

    /** Raised by {@link #await} when the wait ran out. */
    public static final class TimedOut extends RuntimeException {
        public TimedOut(String group, long waitedMs) {
            super("queued " + waitedMs + " ms for model group '" + group + "' without a free deployment");
        }
    }

    private static final class Waiter {
        final int priority;
        final long seq;
        /** Set once the waiter left its line (served, timed out or cancelled); guarded by the line's lock. */
        boolean gone;

        Waiter(int priority, long seq) {
            this.priority = priority;
            this.seq = seq;
        }
    }

    private static final class Line {
        final ReentrantLock lock = new ReentrantLock();
        final Condition changed = lock.newCondition();
        final PriorityQueue<Waiter> waiters = new PriorityQueue<>(
                (a, b) -> a.priority != b.priority ? Integer.compare(a.priority, b.priority) : Long.compare(a.seq, b.seq));
    }

    private static final java.time.Duration HEAD_TTL = java.time.Duration.ofSeconds(3);

    private volatile com.llmate.store.SharedStore store;
    private final String instanceId = java.util.UUID.randomUUID().toString().substring(0, 8);

    /**
     * Makes the line fleet-wide in priority: each instance publishes the best priority it has waiting
     * ({@code queue:{group}:head:{instance}}, 3 s ttl, refreshed while it waits) and a head waiter leaves only when no
     * other instance waits with a lower number. Needs the SCAN capability (Redis, in-memory); on a store without it
     * (JDBC) the line stays per instance. A store error counts as "nobody outranks me".
     */
    public void useSharedStore(com.llmate.store.SharedStore s) {
        this.store = s != null && s.capabilities().contains(com.llmate.store.SharedStore.Capability.SCAN) ? s : null;
    }

    private String headKey(String group) {
        return "queue:" + group + ":head:" + instanceId;
    }

    private void publishHead(String group, int priority) {
        com.llmate.store.SharedStore s = store;
        if (s != null) {
            try {
                s.set(headKey(group), Integer.toString(priority), HEAD_TTL);
            } catch (RuntimeException ignored) {
                // local ordering only while the store is away
            }
        }
    }

    private void withdrawHead(String group) {
        com.llmate.store.SharedStore s = store;
        if (s != null) {
            try {
                s.delete(headKey(group));
            } catch (RuntimeException ignored) {
                // expires by itself
            }
        }
    }

    /** True when another instance waits in {@code group} with a lower priority number than {@code priority}. */
    private boolean outrankedByFleet(String group, int priority) {
        com.llmate.store.SharedStore s = store;
        if (s == null) {
            return false;
        }
        try {
            String mine = headKey(group);
            var keys = s.scan("queue:" + group + ":head:").stream().filter(k -> !k.equals(mine)).toList();
            for (String v : s.getMany(keys).values()) {
                try {
                    if (Integer.parseInt(v) < priority) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                    // not ours
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    private final Map<String, Line> lines = new ConcurrentHashMap<>();
    /** Called with (group, ms) when a queued request leaves the line, served or timed out. */
    private volatile java.util.function.BiConsumer<String, Long> waitObserver = (g, ms) -> { };

    /** Observer of each queued wait (time in the line), for {@code llmate.router.queue.wait}. */
    public void onWaitEnd(java.util.function.BiConsumer<String, Long> observer) {
        this.waitObserver = observer == null ? (g, ms) -> { } : observer;
    }
    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong queued = new AtomicLong();
    private final AtomicLong timedOut = new AtomicLong();
    private final AtomicLong waitedMs = new AtomicLong();

    /** Parses {@code providerOptions.priority}: an integer 0..255; absent gives {@code dflt}; anything else is an {@link IllegalArgumentException}. */
    public static int priorityOf(Object value, int dflt) {
        if (value == null) {
            return dflt;
        }
        int p;
        if (value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
            p = n.intValue();
        } else {
            try {
                p = Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("priority must be an integer between 0 and 255, got '" + value + "'");
            }
        }
        if (p < 0 || p > 255) {
            throw new IllegalArgumentException("priority must be an integer between 0 and 255, got " + p);
        }
        return p;
    }

    /**
     * Returns at once when {@code blocked} is false and nobody of a better rank waits; otherwise waits until it is
     * this request's turn and {@code blocked} is false. Throws {@link TimedOut} after {@code maxWaitMs}.
     */
    public void await(String group, int priority, long maxWaitMs, BooleanSupplier blocked) {
        Line line = lines.computeIfAbsent(group, g -> new Line());
        line.lock.lock();
        try {
            if (line.waiters.isEmpty() && !blocked.getAsBoolean()) {
                return;
            }
            Waiter me = new Waiter(priority, seq.incrementAndGet());
            line.waiters.add(me);
            queued.incrementAndGet();
            long start = System.nanoTime();
            long budget = TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
            try {
                while (true) {
                    boolean head = line.waiters.peek() == me;
                    if (head) {
                        publishHead(group, priority);
                    }
                    if (head && !blocked.getAsBoolean() && !outrankedByFleet(group, priority)) {
                        break;
                    }
                    long left = budget - (System.nanoTime() - start);
                    if (left <= 0) {
                        timedOut.incrementAndGet();
                        throw new TimedOut(group, (System.nanoTime() - start) / 1_000_000);
                    }
                    try {
                        // bounded sleep too: a limit window rolling over frees a deployment without any end()
                        line.changed.awaitNanos(Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new TimedOut(group, (System.nanoTime() - start) / 1_000_000);
                    }
                }
            } finally {
                line.waiters.remove(me);
                if (line.waiters.isEmpty()) {
                    withdrawHead(group);
                }
                long waited = (System.nanoTime() - start) / 1_000_000;
                waitedMs.addAndGet(waited);
                waitObserver.accept(group, waited);
                line.changed.signalAll(); // the next in line re-checks
            }
        } finally {
            line.lock.unlock();
        }
    }

    /** Poll period of an async wait; the blocking {@link #await} wakes on {@link #signal} instead. */
    static final java.time.Duration ASYNC_POLL = java.time.Duration.ofMillis(25);

    /**
     * Non-blocking {@link #await}: the wait is a {@link Mono} that checks its place in the line every
     * {@link #ASYNC_POLL} and completes when it may go, so no thread is held while queued. It fails with
     * {@link TimedOut} after {@code maxWaitMs}. Cancelling the subscription leaves the line. The place in the line is
     * taken when the Mono is subscribed, not when it is built.
     */
    public Mono<Void> awaitAsync(String group, int priority, long maxWaitMs, BooleanSupplier blocked) {
        return Mono.defer(() -> {
            Line line = lines.computeIfAbsent(group, g -> new Line());
            Waiter me;
            line.lock.lock();
            try {
                if (line.waiters.isEmpty() && !blocked.getAsBoolean()) {
                    return Mono.empty();
                }
                me = new Waiter(priority, seq.incrementAndGet());
                line.waiters.add(me);
                queued.incrementAndGet();
            } finally {
                line.lock.unlock();
            }
            long start = System.nanoTime();
            long budget = TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
            return poll(line, me, group, priority, start, budget, blocked)
                    .doOnCancel(() -> leave(line, me, group, start));
        });
    }

    private Mono<Void> poll(Line line, Waiter me, String group, int priority, long start, long budget,
            BooleanSupplier blocked) {
        return Mono.defer(() -> {
            long left;
            line.lock.lock();
            try {
                boolean head = line.waiters.peek() == me;
                if (head) {
                    publishHead(group, priority);
                }
                if (head && !blocked.getAsBoolean() && !outrankedByFleet(group, priority)) {
                    leave(line, me, group, start);
                    return Mono.empty();
                }
                left = budget - (System.nanoTime() - start);
                if (left <= 0) {
                    timedOut.incrementAndGet();
                    leave(line, me, group, start);
                    return Mono.error(new TimedOut(group, (System.nanoTime() - start) / 1_000_000));
                }
            } finally {
                line.lock.unlock();
            }
            return Mono.delay(java.time.Duration.ofNanos(Math.min(left, ASYNC_POLL.toNanos())))
                    .then(poll(line, me, group, priority, start, budget, blocked));
        });
    }

    /** Takes {@code me} out of its line once (served, timed out or cancelled) and wakes the next in line. */
    private void leave(Line line, Waiter me, String group, long start) {
        line.lock.lock();
        try {
            if (me.gone) {
                return;
            }
            me.gone = true;
            line.waiters.remove(me);
            if (line.waiters.isEmpty()) {
                withdrawHead(group);
            }
            long waited = (System.nanoTime() - start) / 1_000_000;
            waitedMs.addAndGet(waited);
            waitObserver.accept(group, waited);
            line.changed.signalAll();
        } finally {
            line.lock.unlock();
        }
    }

    /** A deployment may be free now: wake every line (cheap, waiters re-check). */
    public void signal() {
        for (Line line : lines.values()) {
            line.lock.lock();
            try {
                if (!line.waiters.isEmpty()) {
                    line.changed.signalAll();
                }
            } finally {
                line.lock.unlock();
            }
        }
    }

    public int waiting(String group) {
        Line line = lines.get(group);
        if (line == null) {
            return 0;
        }
        line.lock.lock();
        try {
            return line.waiters.size();
        } finally {
            line.lock.unlock();
        }
    }

    public long totalQueued() { return queued.get(); }
    public long totalTimedOut() { return timedOut.get(); }
    public long totalWaitedMs() { return waitedMs.get(); }
}
