package com.llmate.routing;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class AdmissionQueueTest {

    @Test
    void passesAtOnceWhenNothingBlocks() {
        AdmissionQueue q = new AdmissionQueue();
        q.await("g", 0, 10, () -> false);
        assertEquals(0, q.totalQueued());
    }

    @Test
    void timesOutWhenStillBlocked() {
        AdmissionQueue q = new AdmissionQueue();
        assertThrows(AdmissionQueue.TimedOut.class, () -> q.await("g", 0, 30, () -> true));
        assertEquals(1, q.totalTimedOut());
        assertEquals(0, q.waiting("g"));
    }

    @Test
    void waiterLeavesWhenSignalledAndFree() throws Exception {
        AdmissionQueue q = new AdmissionQueue();
        AtomicBoolean busy = new AtomicBoolean(true);
        Thread t = new Thread(() -> q.await("g", 5, 5000, busy::get));
        t.start();
        while (q.waiting("g") == 0) Thread.sleep(2);
        busy.set(false);
        q.signal();
        t.join(2000);
        assertFalse(t.isAlive());
        assertEquals(1, q.totalQueued());
    }

    @Test
    void lowerPriorityNumberGoesFirst() throws Exception {
        AdmissionQueue q = new AdmissionQueue();
        AtomicBoolean busy = new AtomicBoolean(true);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        List<Thread> ts = new ArrayList<>();
        for (int prio : new int[] {9, 1, 5}) {
            Thread t = new Thread(() -> {
                // each leaver re-blocks the line, so the next one needs its own release
                q.await("g", prio, 10_000, busy::get);
                busy.set(true); // the leaver re-blocks the line, so the next head waits for the next release
                order.add(prio);
            });
            t.start();
            ts.add(t);
            while (q.waiting("g") < ts.size()) Thread.sleep(2);
        }
        for (int i = 0; i < 3; i++) {
            busy.set(false);
            q.signal();
            int want = i + 1;
            long end = System.currentTimeMillis() + 2000;
            while (order.size() < want && System.currentTimeMillis() < end) Thread.sleep(2);
        }
        for (Thread t : ts) t.join(2000);
        assertEquals(List.of(1, 5, 9), order);
    }

    @Test
    void priorityParsing() {
        assertEquals(0, AdmissionQueue.priorityOf(null, 0));
        assertEquals(7, AdmissionQueue.priorityOf(7, 0));
        assertEquals(255, AdmissionQueue.priorityOf("255", 0));
        assertThrows(IllegalArgumentException.class, () -> AdmissionQueue.priorityOf("high", 0));
        assertThrows(IllegalArgumentException.class, () -> AdmissionQueue.priorityOf(256, 0));
        assertThrows(IllegalArgumentException.class, () -> AdmissionQueue.priorityOf(1.5, 0));
        assertThrows(IllegalArgumentException.class, () -> AdmissionQueue.priorityOf(-1, 0));
    }

    @Test
    void twoInstancesOnOneStoreKeepPriorityOrder() throws Exception {
        var store = new com.llmate.store.InMemorySharedStore();
        AdmissionQueue a = new AdmissionQueue();
        AdmissionQueue b = new AdmissionQueue();
        a.useSharedStore(store);
        b.useSharedStore(store);
        AtomicBoolean busy = new AtomicBoolean(true);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Thread ta = new Thread(() -> { a.await("g", 9, 10_000, busy::get); order.add("A9"); });
        Thread tb = new Thread(() -> { b.await("g", 1, 10_000, busy::get); order.add("B1"); });
        ta.start();
        while (a.waiting("g") == 0) Thread.sleep(2);
        tb.start();
        while (b.waiting("g") == 0) Thread.sleep(2);
        Thread.sleep(400); // both heads published
        busy.set(false);
        a.signal(); // only A is woken at once: it must still wait for B (priority 1), which leaves on its own re-check
        ta.join(5000);
        tb.join(5000);
        assertEquals(List.of("B1", "A9"), order);
    }

    @Test
    void storeWithoutScanKeepsTheLineLocal() {
        var noScan = new com.llmate.store.GuardedStore(new com.llmate.store.InMemorySharedStore() {
            @Override public java.util.Set<Capability> capabilities() { return java.util.Set.of(); }
        }, "t");
        AdmissionQueue q = new AdmissionQueue();
        q.useSharedStore(noScan);
        assertThrows(AdmissionQueue.TimedOut.class, () -> q.await("g", 0, 30, () -> true));
        q.await("g", 0, 30, () -> false);
    }

    @Test
    void queueGaugeFollowsTheWaitersOfEachGroup() throws Exception {
        var reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("r", reg));
        var aq = new AdmissionQueue();
        new RoutingMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class))
                .bindQueueGauges(aq, List.of("g"));
        assertEquals(0.0, reg.get("llmate.router.queue.waiting").tag("group", "g").gauge().value());
        Thread t = new Thread(() -> {
            try {
                aq.await("g", 5, 1500, () -> true);
            } catch (AdmissionQueue.TimedOut expected) {
                // the wait runs out on purpose
            }
        });
        t.start();
        long until = System.currentTimeMillis() + 1000;
        while (aq.waiting("g") == 0 && System.currentTimeMillis() < until) {
            Thread.sleep(5);
        }
        assertEquals(1.0, reg.get("llmate.router.queue.waiting").tag("group", "g").gauge().value());
        t.join();
        assertEquals(0.0, reg.get("llmate.router.queue.waiting").tag("group", "g").gauge().value());
    }
}
