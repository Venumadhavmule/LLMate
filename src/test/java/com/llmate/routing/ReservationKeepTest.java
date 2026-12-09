package com.llmate.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ReservationKeepTest {

    @Test
    void keepLeavesTheEstimateAndBlocksLaterRefund() {
        var st = new DeploymentStats();
        var r = st.reserveTokens("k", 500);
        r.keep();
        r.settle(0); // the final no-op of the stream
        assertEquals(500, st.tokensLastMinute("k"));
    }

    @Test
    void settleWithoutKeepRefunds() {
        var st = new DeploymentStats();
        st.reserveTokens("k", 500).settle(0);
        assertEquals(0, st.tokensLastMinute("k"));
    }
}
