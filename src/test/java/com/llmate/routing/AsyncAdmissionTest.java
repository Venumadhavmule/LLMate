package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmStreamChunk;
import com.llmate.provider.ProviderRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/** The queue wait as a {@link reactor.core.publisher.Mono} (round 262): no thread held while queued (LiteLLM scheduler). */
class AsyncAdmissionTest {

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
        var dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.0);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    private static LlmChatRequest req(Map<String, Object> opts) {
        return LlmChatRequest.builder().model("g").userMessage("hi").providerOptions(opts == null ? Map.of() : opts).build();
    }

    private static void awaitTrue(AtomicBoolean flag) throws InterruptedException {
        for (int i = 0; i < 400 && !flag.get(); i++) {
            Thread.sleep(5);
        }
        assertThat(flag.get()).isTrue();
    }

    @Test
    void disabledQueueCompletesAtOnce() {
        LlmRouter r = router(false, Duration.ofMillis(50));
        r.deployments().stats().begin("g-1/m");
        StepVerifier.create(r.admitAsync(req(null))).verifyComplete();
        assertThat(r.admission().totalQueued()).isZero();
    }

    @Test
    void queuedWaitHoldsNoThreadAndGoesWhenTheRequestEnds() throws Exception {
        LlmRouter r = router(true, Duration.ofSeconds(5));
        var st = r.deployments().stats();
        st.begin("g-1/m");
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        // subscribing returns at once although the request is queued (a blocking wait would hang this thread)
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                r.admitAsync(req(null)).subscribe(v -> { }, error::set, () -> done.set(true)));
        Thread.sleep(60);
        assertThat(done.get()).isFalse();
        assertThat(r.admission().waiting("g")).isEqualTo(1);
        st.end("g-1/m", 10);
        awaitTrue(done);
        assertThat(error.get()).isNull();
        assertThat(r.admission().totalQueued()).isEqualTo(1);
    }

    @Test
    void asyncWaitTimesOutWith429() {
        LlmRouter r = router(true, Duration.ofSeconds(5));
        r.deployments().stats().begin("g-1/m");
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> r.admitAsync(req(Map.of("timeout", 0.05))).block(Duration.ofSeconds(2)))
                .isInstanceOf(LlmRateLimitException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2000);
        assertThat(r.admission().waiting("g")).isZero();
    }

    @Test
    void cancellingTheSubscriptionLeavesTheLine() throws Exception {
        LlmRouter r = router(true, Duration.ofSeconds(5));
        var st = r.deployments().stats();
        st.begin("g-1/m");
        Disposable d = r.admitAsync(req(null)).subscribe();
        for (int i = 0; i < 400 && r.admission().waiting("g") == 0; i++) {
            Thread.sleep(5);
        }
        assertThat(r.admission().waiting("g")).isEqualTo(1);
        d.dispose();
        assertThat(r.admission().waiting("g")).isZero();
        st.end("g-1/m", 10);
        StepVerifier.create(r.admitAsync(req(null))).verifyComplete(); // the next request is not held by the dropped one
    }

    @Test
    void queuedStreamPlanIsEmittedWhenTheSlotFrees() throws Exception {
        LlmateProperties props = new LlmateProperties();
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setMaxParallelRequests(1);
        props.setModelList(new ArrayList<>(List.of(e)));
        props.getRouting().getQueue().setEnabled(true);
        props.getRouting().getQueue().setMaxWait(Duration.ofSeconds(5));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        router.deployments().stats().begin("g-1/m");

        AtomicReference<com.llmate.gateway.LlmGateway.StreamPlan> plan = new AtomicReference<>();
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                gateway.chatStreamPlanAsync(req(null)).subscribe(plan::set));
        Thread.sleep(60);
        assertThat(plan.get()).isNull(); // queued: no plan, no call yet
        router.deployments().stats().end("g-1/m", 10);
        for (int i = 0; i < 400 && plan.get() == null; i++) {
            Thread.sleep(5);
        }
        assertThat(plan.get()).isNotNull();
        assertThat(plan.get().primary()).isEqualTo("g-1/m");
        assertThat(plan.get().flux()).isNotNull();
    }
}
