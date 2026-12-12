package com.llmate.routing;

import com.llmate.routing.CongestionGate.*;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CongestionGateTest {

    private final long[] now = {1_000_000};
    private final CongestionGate gate = new CongestionGate(CongestionGate.Settings.defaults(3), () -> now[0]);
    private static final String CAP = "dep";

    private void advance(long ms) {
        now[0] += ms;
    }

    /** Congests the capacity through a pass-through attempt that fails with a 429. */
    private void congest() {
        Reply g = gate.admit(CAP, "first", 0, 5_000);
        assertThat(g).isInstanceOf(PassThrough.class);
        gate.report(CAP, "first", g, Outcome.matchingFailure(0));
        assertThat(gate.congested(CAP)).isTrue();
    }

    @Test
    void aHealthyCapacityAdmitsEveryoneAndKeepsNoState() {
        assertThat(gate.admit(CAP, "a", 0, 0)).isInstanceOf(PassThrough.class);
        assertThat(gate.admit(CAP, "b", 5, 1000)).isInstanceOf(PassThrough.class);
        gate.report(CAP, "a", new PassThrough(0), Outcome.success());
        gate.report(CAP, "b", new PassThrough(0), Outcome.otherFailure());
        assertThat(gate.trackedCapacities()).isZero();
    }

    @Test
    void waitersAreServedByPriorityThenArrivalAndOneProbeRunsAfterTheBackoff() {
        congest();
        // arrivals within the backoff wait; the probe goes to the best priority (lower first), FIFO within it
        assertThat(gate.admit(CAP, "late-low", 5, 30_000)).isInstanceOf(Waiting.class);
        assertThat(gate.admit(CAP, "urgent-1", 1, 30_000)).isInstanceOf(Waiting.class);
        var w = (Waiting) gate.admit(CAP, "urgent-2", 1, 30_000);
        assertThat(w.probeInMs()).isEqualTo(1_000L);
        assertThat(gate.waiting(CAP)).isEqualTo(3);

        advance(1_000);
        // the first poll after the backoff grants the lease to the head of the queue; the others still wait
        assertThat(gate.poll(CAP, "urgent-2")).isInstanceOf(Waiting.class);
        Reply p1 = gate.poll(CAP, "urgent-1");
        assertThat(p1).isInstanceOf(Probe.class);
        assertThat(gate.poll(CAP, "late-low")).isInstanceOf(Waiting.class);
    }

    @Test
    void twoProbeSuccessesRecoverIntoASnapshotThatDrainsInOrderWhileNewArrivalsWait() {
        congest();
        gate.admit(CAP, "w1", 0, 60_000);
        gate.admit(CAP, "w2", 0, 60_000);
        gate.admit(CAP, "w3", 0, 60_000);
        advance(1_000);
        Reply p1 = gate.poll(CAP, "w1");
        assertThat(p1).isInstanceOf(Probe.class);
        gate.report(CAP, "w1", p1, Outcome.success());
        Reply p2 = gate.poll(CAP, "w2"); // the next probe is granted at once (no backoff after a success)
        assertThat(p2).isInstanceOf(Probe.class);
        gate.report(CAP, "w2", p2, Outcome.success());
        assertThat(gate.congested(CAP)).isFalse();

        // recovered: w3 is in the snapshot; a new arrival waits behind it
        assertThat(gate.admit(CAP, "new", 0, 60_000)).isInstanceOf(Waiting.class);
        assertThat(gate.poll(CAP, "new")).isEqualTo(new Waiting(1, null));
        assertThat(gate.poll(CAP, "w3")).isInstanceOf(Released.class);
        // the snapshot is empty: the capacity is healthy and the queued newcomer passes
        assertThat(gate.poll(CAP, "new")).isInstanceOf(PassThrough.class);
        gate.abandon(CAP, "new");
        assertThat(gate.trackedCapacities()).isZero();
    }

    @Test
    void aFailedProbeDoublesTheBackoffAndOtherFailuresDoNotCongest() {
        congest();
        gate.admit(CAP, "w", 0, 120_000);
        advance(1_000);
        Reply p = gate.poll(CAP, "w");
        gate.report(CAP, "w", p, Outcome.matchingFailure(0)); // failed probe: backoff 2 s
        assertThat(gate.poll(CAP, "w")).isInstanceOf(Gone.class); // the probe's owner is out calling; its next attempt re-admits
        var wait = (Waiting) gate.admit(CAP, "w", 0, 120_000);
        assertThat(wait.probeInMs()).isEqualTo(2_000L);
        advance(2_000);
        Reply p2 = gate.poll(CAP, "w");
        assertThat(p2).isInstanceOf(Probe.class);
        // a failure that is not 429 / 529 releases the probe without recovering or congesting further
        gate.report(CAP, "w", p2, Outcome.otherFailure());
        assertThat(gate.congested(CAP)).isTrue();
        // the retry-after of the provider wins over a shorter backoff
        Reply p3 = gate.admit(CAP, "w", 0, 120_000); // the backoff has passed and nobody holds the lease: granted at admission
        assertThat(p3).isInstanceOf(Probe.class);
        gate.report(CAP, "w", p3, Outcome.matchingFailure(10_000));
        assertThat(((Waiting) gate.admit(CAP, "w", 0, 120_000)).probeInMs()).isEqualTo(10_000L);
    }

    @Test
    void aNewFailureFoldsTheSnapshotBackIntoTheQueue() {
        congest();
        gate.admit(CAP, "w1", 0, 60_000);
        gate.admit(CAP, "w2", 0, 60_000);
        gate.admit(CAP, "w3", 0, 60_000);
        advance(1_000);
        for (String id : new String[]{"w1", "w2"}) {
            Reply p = gate.poll(CAP, id);
            assertThat(p).isInstanceOf(Probe.class);
            gate.report(CAP, id, p, Outcome.success());
        }
        assertThat(gate.congested(CAP)).isFalse();
        // a request admitted on the recovered capacity fails again: congested again, w3 is back in the queue
        Reply stray = new PassThrough(0);
        gate.report(CAP, "other", stray, Outcome.matchingFailure(0));
        assertThat(gate.congested(CAP)).isTrue();
        assertThat(gate.waiting(CAP)).isEqualTo(1);
        advance(1_000);
        assertThat(gate.poll(CAP, "w3")).isInstanceOf(Probe.class);
    }

    @Test
    void aLostLeaseExpiresAndTheWaiterGoesBack() {
        congest();
        gate.admit(CAP, "w1", 0, 120_000);
        gate.admit(CAP, "w2", 0, 120_000);
        advance(1_000);
        Reply p = gate.poll(CAP, "w1");
        assertThat(gate.renew(CAP, "w1", ((Probe) p).token())).isTrue();
        advance(11_000); // the lease (10 s) was not renewed
        assertThat(gate.renew(CAP, "w1", ((Probe) p).token())).isFalse();
        // w2 gets the next probe; the stale report of w1 counts for nothing
        assertThat(gate.poll(CAP, "w2")).isInstanceOf(Probe.class);
        gate.report(CAP, "w1", p, Outcome.success());
        assertThat(gate.congested(CAP)).isTrue();
    }

    @Test
    void aFullQueueRejectsAndADeadlineEndsTheWait() {
        congest();
        gate.admit(CAP, "a", 0, 3_000);
        gate.admit(CAP, "b", 0, 60_000);
        gate.admit(CAP, "c", 0, 60_000);
        assertThat(gate.admit(CAP, "d", 0, 60_000)).isInstanceOf(QueueFull.class);
        assertThat(gate.admit(CAP, "e", 0, 0)).isInstanceOf(Gone.class); // no budget left on a congested capacity
        advance(3_000);
        assertThat(gate.poll(CAP, "a")).isInstanceOf(Gone.class); // its deadline passed
        gate.abandon(CAP, "b");
        gate.abandon(CAP, "c");
        assertThat(gate.waiting(CAP)).isZero();
    }
}
