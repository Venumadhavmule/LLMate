package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.routing.AdaptiveSignals.Turn;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveSessionsTest {

    private final long[] now = {0};
    private final AdaptiveSessions sessions = new AdaptiveSessions(2, Duration.ofHours(24), () -> now[0]);

    private static Turn user(String s) {
        return new Turn(s, null, null, null, null);
    }

    @Test
    void signalsAreCreditedToThePreviousTurnsModelAndFirstTurnType() {
        assertThat(sessions.onTurn("s", user("never mind"))).isEmpty(); // unknown session
        sessions.onPick("s", "big", RequestType.CODE_GENERATION);
        var a = sessions.onTurn("s", user("forget it")).orElseThrow();
        assertThat(a.model()).isEqualTo("big");
        assertThat(a.type()).isEqualTo(RequestType.CODE_GENERATION);
        assertThat(a.delta().disengagement()).isEqualTo(1);
        assertThat(sessions.onTurn("s", user("tell me more"))).isEmpty(); // nothing fired

        // the router switches model: later signals go to the new one, the type stays the first turn's
        sessions.onPick("s", "small", RequestType.WRITING);
        var b = sessions.onTurn("s", user("give up")).orElseThrow();
        assertThat(b.model()).isEqualTo("small");
        assertThat(b.type()).isEqualTo(RequestType.CODE_GENERATION);
        assertThat(sessions.modelOf("s")).contains("small");
    }

    @Test
    void sessionsExpireAfterTheTtlAndTheLeastRecentIsEvicted() {
        sessions.onPick("a", "m", RequestType.GENERAL);
        sessions.onPick("b", "m", RequestType.GENERAL);
        sessions.modelOf("a"); // a is now more recent than b
        sessions.onPick("c", "m", RequestType.GENERAL);
        assertThat(sessions.modelOf("b")).isEmpty();
        assertThat(sessions.modelOf("a")).contains("m");
        now[0] += Duration.ofHours(25).toMillis();
        assertThat(sessions.modelOf("a")).isEmpty();
        assertThat(sessions.onTurn("c", user("forget it"))).isEmpty();
    }
}
