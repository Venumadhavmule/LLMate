package com.llmate.store;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Tells every instance that the configuration changed (hot reload, 1.4). Uses the store's pub/sub when it has the
 * capability; otherwise the last message is kept under {@code config:last} with a sequence number and each instance polls it.
 * A message is delivered at most once per instance (a poll never replays one it has seen).
 */
public final class ConfigChannel implements AutoCloseable {

    private static final String CHANNEL = "config:changes";
    private static final String LAST = "config:last";
    private static final String SEQ = "config:seq";

    private final SharedStore store;
    private ScheduledExecutorService poller;
    private SharedStore.Subscription subscription;
    private volatile long seen;

    public ConfigChannel(SharedStore store) {
        this.store = store;
    }

    /** Announces a change to the other instances (and this one, if it listens). */
    public void publish(String payload) {
        long seq = (long) store.increment(SEQ, 1, null);
        store.set(LAST, seq + ":" + payload, Duration.ofHours(1));
        if (store.capabilities().contains(SharedStore.Capability.PUB_SUB)) {
            store.publish(CHANNEL, payload);
        }
    }

    /**
     * Calls {@code listener} for each change published from now on. With pub/sub the push is immediate; without, within
     * {@code pollInterval}. The listener must not throw.
     */
    public synchronized void listen(Consumer<String> listener, Duration pollInterval) {
        close();
        if (store.capabilities().contains(SharedStore.Capability.PUB_SUB)) {
            subscription = store.subscribe(CHANNEL, listener);
            return;
        }
        seen = currentSeq();
        poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llmate-config-poll");
            t.setDaemon(true);
            return t;
        });
        poller.scheduleWithFixedDelay(() -> poll(listener), pollInterval.toMillis(), pollInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    private long currentSeq() {
        try {
            return store.get(LAST).map(v -> Long.parseLong(v.substring(0, v.indexOf(':')))).orElse(0L);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** One poll; public for tests. */
    public void poll(Consumer<String> listener) {
        try {
            String v = store.get(LAST).orElse(null);
            if (v == null) {
                return;
            }
            int i = v.indexOf(':');
            long seq = Long.parseLong(v.substring(0, i));
            if (seq > seen) {
                seen = seq;
                listener.accept(v.substring(i + 1));
            }
        } catch (RuntimeException e) {
            // store down: the next poll tries again
        }
    }

    @Override
    public synchronized void close() {
        if (subscription != null) {
            subscription.close();
            subscription = null;
        }
        if (poller != null) {
            poller.shutdownNow();
            poller = null;
        }
    }
}
