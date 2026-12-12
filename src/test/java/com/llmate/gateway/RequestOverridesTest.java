package com.llmate.gateway;

import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RequestOverridesTest {

    private static LlmChatRequest with(Map<String, Object> o) {
        return LlmChatRequest.builder().model("m").userMessage("x").providerOptions(o).build();
    }

    @Test
    void parsesNumbersAndStringsAndIgnoresJunk() {
        assertThat(RequestOverrides.timeoutOverride(with(Map.of("timeout", "2.5")))).isEqualTo(Duration.ofMillis(2500));
        assertThat(RequestOverrides.timeoutOverride(with(Map.of("timeout", "abc")))).isNull();
        assertThat(RequestOverrides.timeoutOverride(with(Map.of("timeout", -1)))).isNull();
        assertThat(RequestOverrides.streamTimeoutOverride(with(Map.of("timeout", 3)))).isEqualTo(Duration.ofSeconds(3));
        assertThat(RequestOverrides.streamTimeoutOverride(with(Map.of("stream_timeout", 1, "timeout", 3)))).isEqualTo(Duration.ofSeconds(1));
        assertThat(RequestOverrides.streamIdleTimeoutOverride(with(Map.of("stream_idle_timeout", "4")))).isEqualTo(Duration.ofSeconds(4));
        assertThat(RequestOverrides.retriesOverride(with(Map.of("num_retries", -2)))).isEqualTo(0);
        assertThat(RequestOverrides.retriesOverride(with(Map.of("num_retries", "3")))).isEqualTo(3);
        assertThat(RequestOverrides.retriesOverride(with(Map.of()))).isNull();
    }
}
