package com.llmate.gateway;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.routing.CongestionGate;
import com.llmate.routing.CongestionGate.Outcome;
import com.llmate.routing.CongestionGate.Reply;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Blocking side of the dynamic queue (LiteLLM {@code dynamic_queue_router.py}): before an attempt on a deployment it asks
 * the {@link CongestionGate}; a healthy deployment passes at once, a congested one holds the attempt in the queue until it
 * is granted (a pass, a probe or a release from the recovery snapshot). A probe's lease is renewed while its call runs.
 * The request's queue budget ({@link Budget}) starts at its first wait and spans all its attempts; a full queue or a spent
 * budget is a {@link Rejected} 429 that the call loop must not retry, fall back from, or cool the deployment for.
 */
public final class DynamicQueueAdmission {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DynamicQueueAdmission.class);

    /** Terminal queue refusal (full queue, or the request's queue budget ran out): no retry, no fallback, no cooldown. */
    public static final class Rejected extends LlmRateLimitException {
        public Rejected(String message) {
            super(message);
        }
    }

    /** The queue time one request may still spend, shared by all its attempts. */
    public static final class Budget {
        private long deadlineMs = -1;

        long remaining(long now, long queueTimeoutMs) {
            if (deadlineMs < 0) {
                deadlineMs = now + queueTimeoutMs;
            }
            return Math.max(0, deadlineMs - now);
        }
    }

    /** Waits between polls: injectable so tests run on a fake clock. */
    @FunctionalInterface
    public interface Waiter {
        void sleep(long ms) throws InterruptedException;
    }

    /** One admitted attempt; {@link #report} its outcome, then {@link #close}. */
    public final class Ticket implements AutoCloseable {
        private final String capacity;
        private final String waiterId;
        private final Reply grant;
        private ScheduledFuture<?> renewal;
        private boolean reported;

        private Ticket(String capacity, String waiterId, Reply grant) {
            this.capacity = capacity;
            this.waiterId = waiterId;
            this.grant = grant;
            if (grant instanceof CongestionGate.Probe p) {
                long every = Math.max(1, gate.leaseMs() / 3);
                renewal = renewals.scheduleAtFixedRate(() -> gate.renew(capacity, waiterId, p.token()), every, every, TimeUnit.MILLISECONDS);
            }
        }

        public void success() {
            report(Outcome.success());
        }

        /** A 429 / 529: congests the deployment; {@code retryAfter} (may be null) lengthens the backoff. */
        public void overloaded(Duration retryAfter) {
            report(Outcome.matchingFailure(retryAfter == null ? 0 : retryAfter.toMillis()));
        }

        public void otherFailure() {
            report(Outcome.otherFailure());
        }

        private void report(Outcome o) {
            if (reported) {
                return;
            }
            reported = true;
            stopRenewal();
            if (grant != null) {
                try {
                    gate.report(capacity, waiterId, grant, o);
                } catch (RuntimeException e) {
                    log.warn("LLMate: dynamic queue report failed, going on: {}", e.toString());
                }
            }
        }

        private void stopRenewal() {
            if (renewal != null) {
                renewal.cancel(false);
                renewal = null;
            }
        }

        /** An attempt that left without a report releases a probe's lease without counting anything. */
        @Override
        public void close() {
            stopRenewal();
            if (!reported && grant instanceof CongestionGate.Probe) {
                try {
                    gate.abandon(capacity, waiterId);
                } catch (RuntimeException e) {
                    log.warn("LLMate: dynamic queue release failed, going on: {}", e.toString());
                }
            }
        }
    }

    private final CongestionGate gate;
    private final long queueTimeoutMs;
    private final LongSupplier clockMs;
    private final Waiter waiter;
    private final ScheduledExecutorService renewals = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "llmate-dynamic-queue-lease");
        t.setDaemon(true);
        return t;
    });

    public DynamicQueueAdmission(CongestionGate gate, Duration queueTimeout, LongSupplier clockMs, Waiter waiter) {
        this.gate = gate;
        this.queueTimeoutMs = queueTimeout.toMillis();
        this.clockMs = clockMs;
        this.waiter = waiter;
    }

    public CongestionGate gate() {
        return gate;
    }

    /**
     * Waits for the turn of an attempt on {@code capacity}. Returns the ticket to report to, or throws {@link Rejected}
     * (queue full, or {@code budget} spent). A thread interrupt ends the wait with a 429 and the waiter's place is released.
     */
    public Ticket admit(Budget budget, String capacity, int priority) {
        try {
            return admitOrThrow(budget, capacity, priority);
        } catch (Rejected e) {
            throw e;
        } catch (RuntimeException e) {
            // the shared state cannot be read or written: the request goes on as without the queue (LiteLLM: Redis unreachable)
            log.warn("LLMate: dynamic queue unavailable for {}, going on without it: {}", capacity, e.toString());
            return new Ticket(capacity, "", null);
        }
    }

    private Ticket admitOrThrow(Budget budget, String capacity, int priority) {
        String id = UUID.randomUUID().toString();
        long now = clockMs.getAsLong();
        long left = budget.remaining(now, queueTimeoutMs);
        try {
            Reply r = gate.admit(capacity, id, priority, left);
            while (true) {
                switch (r) {
                    case CongestionGate.PassThrough p -> {
                        return new Ticket(capacity, id, r);
                    }
                    case CongestionGate.Probe p -> {
                        return late(budget, capacity, id, r);
                    }
                    case CongestionGate.Released p -> {
                        return late(budget, capacity, id, r);
                    }
                    case CongestionGate.QueueFull f -> throw new Rejected("Dynamic queue full for " + capacity);
                    case CongestionGate.Gone g -> throw new Rejected("Dynamic queue wait timed out for " + capacity);
                    case CongestionGate.Waiting w -> {
                        long remaining = budget.remaining(clockMs.getAsLong(), queueTimeoutMs);
                        if (remaining <= 0) {
                            throw new Rejected("Dynamic queue wait timed out for " + capacity);
                        }
                        waiter.sleep(Math.min(delay(w), remaining));
                        r = gate.poll(capacity, id);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            gate.abandon(capacity, id);
            throw new Rejected("Dynamic queue wait interrupted for " + capacity);
        } catch (RuntimeException e) {
            try {
                gate.abandon(capacity, id);
            } catch (RuntimeException ignored) {
                // the store is the problem; nothing more to release
            }
            throw e;
        }
    }

    /** A grant that arrives after the budget ran out is a timeout (LiteLLM {@code _in_time}); a healthy pass never is. */
    private Ticket late(Budget budget, String capacity, String id, Reply grant) {
        if (budget.remaining(clockMs.getAsLong(), queueTimeoutMs) <= 0) {
            gate.abandon(capacity, id);
            throw new Rejected("Dynamic queue wait timed out for " + capacity);
        }
        return new Ticket(capacity, id, grant);
    }

    private static long delay(CongestionGate.Waiting w) {
        if (w.ahead() == null && w.probeInMs() != null) {
            return Math.max(250, Math.min(w.probeInMs(), 1_000));
        }
        if (w.ahead() == null) {
            return 250;
        }
        return Math.min(250, 10L * (w.ahead() + 1));
    }

    /** Stops the lease renewal thread. */
    public void shutdown() {
        renewals.shutdownNow();
    }

    /** Whether {@code e} is one of the queue's own refusals. */
    public static boolean isRejection(Throwable e) {
        return e instanceof Rejected;
    }

    /** Whether a provider failure congests a deployment: HTTP 429 or 529 (provider overloaded). */
    public static boolean isOverload(LlmException e) {
        int s = e.upstreamStatus();
        return s == 429 || s == 529 || (s < 0 && e.failureKind() == com.llmate.exception.LlmFailureKind.RATE_LIMIT);
    }
}
