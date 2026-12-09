package com.llmate.routing;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Every queued wait reports its group and its time in the line (served or timed out), for llmate.router.queue.wait. */
class QueueWaitObserverTest {

    @Test
    void aTimedOutWaitIsReportedWithItsGroupAndTime() {
        AdmissionQueue q = new AdmissionQueue();
        List<String> seen = new ArrayList<>();
        List<Long> ms = new ArrayList<>();
        q.onWaitEnd((g, m) -> { seen.add(g); ms.add(m); });
        assertThatThrownBy(() -> q.await("g", 100, 30, () -> true)).isInstanceOf(AdmissionQueue.TimedOut.class);
        assertThat(seen).containsExactly("g");
        assertThat(ms.get(0)).isGreaterThanOrEqualTo(25L);
    }

    @Test
    void aRequestThatPassesAtOnceIsNotQueuedSoNotReported() {
        AdmissionQueue q = new AdmissionQueue();
        List<String> seen = new ArrayList<>();
        q.onWaitEnd((g, m) -> seen.add(g));
        q.await("g", 100, 30, () -> false);
        assertThat(seen).isEmpty();
    }
}
