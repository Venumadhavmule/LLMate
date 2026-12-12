package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.ProviderRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdmissionQueueRoutingTest {

    private static LlmRouter router(boolean queue, Duration maxWait) {
        LlmateProperties props = new LlmateProperties();
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setMaxParallelRequests(1);
        props.setModelList(new ArrayList<>(List.of(e)));
        props.getRouting().getQueue().setEnabled(queue);
        props.getRouting().getQueue().setMaxWait(maxWait);
        var factory = new DeploymentGroupTest.FakeFactory();
        var dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()), List.of(factory), () -> 0.0);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    private static LlmChatRequest req(Map<String, Object> opts) {
        return LlmChatRequest.builder().model("g").userMessage("hi").providerOptions(opts == null ? Map.of() : opts).build();
    }

    @Test
    void disabledQueueNeverWaits() {
        LlmRouter r = router(false, Duration.ofMillis(50));
        r.deployments().stats().begin("g-1/m");
        r.admit(req(null)); // returns at once: the pick falls back to the saturated deployment
        assertThat(r.admission().totalQueued()).isZero();
    }

    @Test
    void nonChatCallsWaitAndTimeOutLikeChat() throws Exception {
        LlmRouter r = router(true, Duration.ofSeconds(5));
        var st = r.deployments().stats();
        st.begin("g-1/m");
        Thread t = new Thread(() -> r.admitOp(null, "g", null, null));
        t.start();
        while (r.admission().waiting("g") == 0) Thread.sleep(2);
        st.end("g-1/m", 10);
        t.join(2000);
        assertThat(t.isAlive()).isFalse();
        // a saturated group and a short request timeout: 429 after the timeout, not the queue's maximum
        st.begin("g-1/m");
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> r.admitOp(null, "g", 0.05, null)).isInstanceOf(LlmRateLimitException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2000);
        // provider/model targets and unknown groups never wait
        r.admitOp("openai", "g", null, null);
        r.admitOp(null, "not-a-group", null, null);
    }

    @Test
    void waitsUntilARequestEndsThenGoes() throws Exception {
        LlmRouter r = router(true, Duration.ofSeconds(5));
        var st = r.deployments().stats();
        st.begin("g-1/m");
        Thread t = new Thread(() -> r.admit(req(Map.of("priority", 3))));
        t.start();
        while (r.admission().waiting("g") == 0) Thread.sleep(2);
        st.end("g-1/m", 10);
        t.join(2000);
        assertThat(t.isAlive()).isFalse();
        assertThat(r.admission().totalQueued()).isEqualTo(1);
    }

    @Test
    void answers429WhenTheWaitRunsOut() {
        LlmRouter r = router(true, Duration.ofMillis(40));
        r.deployments().stats().begin("g-1/m");
        assertThatThrownBy(() -> r.admit(req(null))).isInstanceOf(LlmRateLimitException.class);
    }

    @Test
    void requestTimeoutShortensTheWait() {
        LlmRouter r = router(true, Duration.ofSeconds(60));
        r.deployments().stats().begin("g-1/m");
        long t0 = System.currentTimeMillis();
        assertThatThrownBy(() -> r.admit(req(Map.of("timeout", 0.05)))).isInstanceOf(LlmRateLimitException.class);
        assertThat(System.currentTimeMillis() - t0).isLessThan(5000);
    }

    @Test
    void badPriorityIsA400() {
        LlmRouter r = router(true, Duration.ofSeconds(1));
        assertThatThrownBy(() -> r.admit(req(Map.of("priority", "urgent")))).isInstanceOf(LlmException.class)
                .hasMessageContaining("priority");
    }
}
