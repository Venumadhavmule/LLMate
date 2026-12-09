package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmFailureKind;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class StormAlertsTest {

    @Test
    void anAlertFiresAtTheThresholdAndOnlyOncePerInterval() {
        var cfg = new LlmateProperties.AlertingConfig();
        cfg.setThresholdPerMinute(3);
        AtomicLong now = new AtomicLong(0);
        List<String> out = new ArrayList<>();
        var a = new StormAlerts(cfg, now::get, out::add);
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        assertThat(out).isEmpty();
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        assertThat(out).hasSize(1).first().asString().contains("3 failures");
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        assertThat(out).hasSize(1);
        now.addAndGet(5 * 60_000 + 1);
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        a.onFailure("g-1/m", LlmFailureKind.RATE_LIMIT);
        assertThat(out).hasSize(2);
    }

    @Test
    void eventsOlderThanAMinuteDoNotCountAndZeroDisablesIt() {
        var cfg = new LlmateProperties.AlertingConfig();
        cfg.setThresholdPerMinute(2);
        AtomicLong now = new AtomicLong(0);
        List<String> out = new ArrayList<>();
        var a = new StormAlerts(cfg, now::get, out::add);
        a.onCooldown("x", java.time.Duration.ofSeconds(1), LlmFailureKind.RATE_LIMIT);
        now.addAndGet(61_000);
        a.onCooldown("x", java.time.Duration.ofSeconds(1), LlmFailureKind.RATE_LIMIT);
        assertThat(out).isEmpty();
        var off = new StormAlerts(new LlmateProperties.AlertingConfig(), now::get, out::add);
        for (int i = 0; i < 50; i++) {
            off.onFallback("a", "b", LlmFailureKind.RATE_LIMIT);
        }
        assertThat(out).isEmpty();
    }
}
