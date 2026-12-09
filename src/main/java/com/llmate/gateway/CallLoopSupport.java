package com.llmate.gateway;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.config.LlmateProperties;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.Cooldowns;
import com.llmate.routing.CostCalculator;
import com.llmate.routing.Deployment;
import com.llmate.routing.FallbackChains;
import com.llmate.routing.LlmRouter;
import com.llmate.routing.ProviderResolution;
import com.llmate.routing.RetryPolicy;
import com.llmate.routing.RoutingDecision;
import com.llmate.routing.RoutingMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoubleSupplier;

/**
 * Helpers shared by the blocking chat loop ({@link LlmGateway}), the stream loop and the non-chat loop
 * ({@link NonChatCallLoop}): the per-attempt accounting and hard limits, the timeouts, the typed error mapping and
 * the failover planning (siblings of the group, then the fallback chain, cooldown-aware). Moved out of
 * {@code LlmGateway} without behaviour change (round 261).
 */
final class CallLoopSupport {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmRouter router;
    private final LlmateProperties props;
    private final RetryPolicy retryPolicy;
    private final FallbackChains fallbackChains;
    private final RoutingMetrics metrics;
    private final Cooldowns cooldowns;
    private final CostService costs;

    CallLoopSupport(LlmRouter router, LlmateProperties props, RetryPolicy retryPolicy, FallbackChains fallbackChains,
            RoutingMetrics metrics, Cooldowns cooldowns, CostService costs) {
        this.costs = costs;
        this.router = router;
        this.props = props;
        this.retryPolicy = retryPolicy;
        this.fallbackChains = fallbackChains;
        this.metrics = metrics;
        this.cooldowns = cooldowns;
    }

    /** One DEBUG line summarising the routing decision of a non-chat call. */
    void logOpDecision(LlmCapability cap, String group, List<String> keys, ProviderResolution primary,
                               Set<String> attempted, String served, int fallbackDepth, int retries, LlmException error) {
        if (!log.isDebugEnabled() && !metrics.hasListeners()) {
            return;
        }
        var d = new RoutingDecision(cap.name(), group, keys, primary.describe(), List.copyOf(attempted), served,
                fallbackDepth, retries, error == null ? null : error.failureKind());
        log.debug(d.toLogLine());
        metrics.decision(d);
    }

    /**
     * Fallback candidates of a chain: resolvable, not yet attempted, passing {@code extra}. Targets in cooldown are
     * dropped, unless that would leave nothing: then all of them are kept (LiteLLM's safety net, an all-cooling
     * chain must still be tried rather than fail without a call).
     */
    List<ProviderResolution> fallbackTargets(List<String> chain, Set<String> attempted,
                                                     java.util.function.Predicate<ProviderResolution> extra,
                                                     Set<String> tags) {
        List<ProviderResolution> eligible = new java.util.ArrayList<>();
        for (String entry : chain) {
            Optional<ProviderResolution> r = router.resolveTarget(entry, tags);
            if (r.isPresent() && !attempted.contains(r.get().describe())
                    && (extra == null || extra.test(r.get()))) {
                eligible.add(r.get());
            }
        }
        List<ProviderResolution> healthy = eligible.stream().filter(r -> !cooldowns.isCoolingDown(r.describe())).toList();
        if (healthy.isEmpty() && !eligible.isEmpty()) {
            log.warn("LLMate: every fallback target is cooling down, trying them anyway: {}", eligible);
            return eligible;
        }
        return healthy;
    }

    /**
     * Where to go after {@code primary} failed with {@code kind}: first the other deployments of its model group
     * (not for content-policy failures, which another deployment of the same model repeats; a context-window failure
     * tries them too, since their own window may be larger, and each refuses before any call), then the fallback chain.
     */
    List<ProviderResolution> failoverTargets(LlmFailureKind kind, List<String> keys, ProviderResolution primary,
            Set<String> attempted, java.util.function.Predicate<ProviderResolution> extra,
            Set<String> tags) {
        List<ProviderResolution> out = new java.util.ArrayList<>();
        if (kind != LlmFailureKind.CONTENT_POLICY) {
            List<ProviderResolution> sib = router.deployments().siblings(primary, tags).stream()
                    .filter(r -> !attempted.contains(r.describe()) && (extra == null || extra.test(r))).toList();
            List<ProviderResolution> healthy = sib.stream().filter(r -> !cooldowns.isCoolingDown(r.describe())).toList();
            out.addAll(healthy.isEmpty() ? sib : healthy);
        }
        out.addAll(fallbackTargets(fallbackChains.chainFor(kind, keys), attempted, extra, tags));
        return out;
    }

    /** Timeout of one call: request {@code timeout}, else the deployment's, else {@code llmate.routing.timeout}, else null. */
    /** Retry budget: request value, else the deployment's {@code num-retries}, else the router policy. */
    int retryBudget(Integer requestOverride, ProviderResolution target, String group, LlmException failure) {
        if (requestOverride != null) {
            return requestOverride;
        }
        Integer d = router.deployments().numRetriesOf(target.resolvedProvider());
        return d != null ? d : retryPolicy.budget(group, failure.failureKind());
    }

    Duration defaultTimeout(ProviderResolution target) {
        Duration d = router.deployments().timeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getTimeout();
    }

    /** Counts the call as in flight on its deployment and records its latency when it succeeds. */
    <T> T measured(ProviderResolution target, java.util.function.Supplier<T> call) {
        return measured(target, null, call);
    }

    /**
     * As above; with {@code routed} and a {@code tpm} cap on the deployment, the estimated tokens are reserved before
     * the call and replaced by the real usage after it (refunded when the call fails).
     */
    <T> T measured(ProviderResolution target, LlmChatRequest routed, java.util.function.Supplier<T> call) {
        var stats = router.deployments().stats();
        String key = target.describe();
        long t0 = System.nanoTime();
        var admission = admitAttempt(target, routed);
        var reservation = admission.reservation();
        var claim = admission.claim();
        long latency = -1;
        try {
            T r = call.get();
            latency = (System.nanoTime() - t0) / 1_000_000;
            metrics.deploymentLatency(key, latency, false);
            long used = r instanceof com.llmate.model.LlmChatResponse cr && cr.getUsage() != null
                    ? cr.getUsage().getTotalTokens() : 0;
            if (r instanceof com.llmate.model.LlmChatResponse ur) {
                stats.settleUsage(key, claim, ur.getUsage());
                if (ur.getUsage() != null) {
                    latency = com.llmate.routing.DeploymentStats.latencySample(latency, ur.getUsage().getCompletionTokens(),
                            props.getRouting().getStrategyArgs().getOrDefault("latency-per-token", 0.0) > 0);
                }
            }
            if (reservation != null) {
                reservation.settle(used);
            } else {
                stats.addTokens(key, (int) used);
            }
            return r;
        } catch (com.llmate.exception.LlmException e) {
            // a timeout counts as a very slow sample so latency-based routing steers away (LiteLLM time_to_penalize)
            double penalty = props.getRouting().getStrategyArgs().getOrDefault("timeout-penalty-ms", 60_000.0);
            if (penalty > 0 && e.failureKind() == com.llmate.exception.LlmFailureKind.TIMEOUT) {
                latency = (long) penalty;
            }
            throw e;
        } finally {
            if (reservation != null) {
                reservation.settle(0); // no-op after a success; refunds a failed call
            }
            if (claim != null) {
                claim.refund(); // no-op after a success; refunds a failed call
            }
            stats.end(key, latency);
        }
    }

    /**
     * Counts one attempt on {@code target} (in-flight, request window). With hard limits on, the request and token
     * windows are checked and taken together ({@link DeploymentStats#tryBegin}); a refusal throws before the call.
     * Returns the token claim when the deployment has a {@code tpm} cap (else null).
     */
    com.llmate.routing.DeploymentStats.Admission admitAttempt(ProviderResolution target, LlmChatRequest routed) {
        var stats = router.deployments().stats();
        String key = target.describe();
        if (routed == null || !props.getRouting().isHardLimits()) {
            stats.begin(key);
            return new com.llmate.routing.DeploymentStats.Admission(true, null, null);
        }
        var d = router.deployments().deploymentOf(key);
        long in = com.llmate.routing.ContextWindowCheck.estimateTokens(routed, routed.getModel());
        long out = routed.getMaxTokens() != null ? routed.getMaxTokens() : 0;
        var caps = d == null ? com.llmate.routing.DeploymentStats.Caps.NONE
                : new com.llmate.routing.DeploymentStats.Caps(d.rpm(), d.tpm(),
                        router.deployments().extraLimit(d, 0), router.deployments().extraLimit(d, 1));
        var admission = stats.tryBegin(key, caps, in + out, in, out);
        if (!admission.accepted()) {
            throw new LlmRateLimitException("Deployment " + key + " is at its configured limit", stats.untilMinuteReset(), null);
        }
        return admission;
    }

    /** Runs {@code call} bounded by {@code limit} (null = unbounded, runs inline). See {@link #chatWithTimeout}. */
    static <T> T withTimeout(String provider, Duration limit, java.util.function.Supplier<T> call) {
        if (limit == null) {
            return call.get();
        }
        java.util.concurrent.CompletableFuture<T> f = new java.util.concurrent.CompletableFuture<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                f.complete(call.get());
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        });
        try {
            return f.get(limit.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            t.interrupt();
            throw new com.llmate.exception.LlmProviderException(provider,
                    "Request timed out after " + limit.toMillis() + " ms", 408);
        } catch (InterruptedException e) {
            t.interrupt();
            Thread.currentThread().interrupt();
            throw new com.llmate.exception.LlmProviderException(provider, "Interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException re) {
                throw re;
            }
            throw new com.llmate.exception.LlmProviderException(provider, String.valueOf(c), c);
        }
    }

    /** Typed failure for anything an adapter or mock threw; caller errors are passed through. */
    LlmException classify(String provider, Throwable ex) {
        return ProviderErrorClassifier.classify(provider, ex);
    }

    static boolean isCallerError(Throwable ex) {
        return ex instanceof IllegalArgumentException || ex instanceof UnsupportedOperationException;
    }

    LlmException cooledPrimary(Set<String> attempted, List<String> keys, ProviderResolution primary,
            java.util.function.Predicate<ProviderResolution> usable, Set<String> tags) {
        if (primary.group() != null || !cooldowns.isCoolingDown(primary.describe())) {
            return null;
        }
        Set<String> skip = new LinkedHashSet<>(attempted);
        skip.add(primary.describe());
        boolean healthy = failoverTargets(LlmFailureKind.INTERNAL_SERVER, keys, primary, skip, usable, tags)
                .stream().anyMatch(r -> !cooldowns.isCoolingDown(r.describe()));
        if (!healthy) {
            return null;
        }
        log.warn("LLMate: {} is cooling down, going straight to its fallbacks", primary.describe());
        attempted.add(primary.describe());
        return new com.llmate.exception.LlmProviderException(primary.resolvedProvider(),
                "cooling down, call skipped", 503, LlmFailureKind.INTERNAL_SERVER, null, null);
    }

    /**
     * LiteLLM {@code Backoff::Immediate}: when a free sibling exists the retry goes to it at once (no wait, no fallback
     * depth). The one place the three call loops (chat, stream, non-chat) share; the caller counts the retry.
     */
    boolean immediateRepick(ProviderResolution target, LlmException failure, boolean freeSibling) {
        if (freeSibling) {
            metrics.retry(target.resolvedProvider(), target.group(), failure.failureKind());
        }
        return freeSibling;
    }

    boolean hasFreeSibling(ProviderResolution target, Set<String> attempted, Set<String> effectiveTags,
            java.util.function.Predicate<ProviderResolution> usable) {
        if (target.group() == null) {
            return false;
        }
        return router.deployments().siblings(target, effectiveTags).stream()
                .anyMatch(r -> !attempted.contains(r.describe()) && !cooldowns.isCoolingDown(r.describe())
                        && (usable == null || usable.test(r)));
    }

    /** Hard limits: refuse a saturated deployment before calling it (no retry, no cooldown; the chain moves on). */
    void checkHardLimit(ProviderResolution target) {
        var bud = router.deployments().budgets();
        if (!bud.isEmpty()) {
            var d = router.deployments().deploymentOf(target);
            if (bud.isOver(d.map(Deployment::providerType).orElse(target.resolvedProvider()), d.map(Deployment::id).orElse(target.resolvedProvider()))) {
                throw new com.llmate.exception.LlmBudgetExceededException("Budget exceeded for " + target.describe());
            }
        }
        if (props.getRouting().isHardLimits() && router.deployments().limitReached(target.describe())) {
            throw new LlmRateLimitException("Deployment " + target.describe() + " is at its configured limit",
                    router.deployments().stats().untilMinuteReset(), null);
        }
    }

    /** One DEBUG line summarising the routing decision of a blocking or streaming chat call. */
    void logDecision(LlmGateway.CallState st, ProviderResolution primary, ProviderResolution served, LlmException error,
                             com.llmate.model.LlmUsage usage) {
        if (!log.isDebugEnabled() && !metrics.hasListeners()) {
            return;
        }
        var d = new RoutingDecision("chat", st.group, st.keys, primary.describe(), List.copyOf(st.attempted),
                served == null ? null : served.describe(), st.fallbackDepth, st.retries,
                error == null ? null : error.failureKind(), debugCost(served, usage), st.candidates,
                st.processed.getComplexityTier());
        log.debug(d.toLogLine());
        metrics.decision(d);
    }

    /** {@code providerOptions.include_routing=true}: end the stream with a routing summary event. */
    boolean includeRouting(LlmChatRequest r) {
        Object v = r == null || r.getProviderOptions() == null ? null : r.getProviderOptions().get("include_routing");
        if (v == null) {
            return props.getRouting().isExposeDecision();
        }
        return Boolean.TRUE.equals(v) || (v instanceof String s && Boolean.parseBoolean(s.trim()));
    }

    RetryPolicy.Context retryContext(LlmGateway.CallState st) {
        return RetryPolicy.Context.single(
                fallbackChains.hasContextWindowChain(st.keys),
                fallbackChains.hasContentPolicyChain(st.keys),
                fallbackChains.hasRegularChain(st.keys));
    }

    Double debugCost(ProviderResolution served, com.llmate.model.LlmUsage usage) {
        if (served == null || usage == null) {
            return null;
        }
        var c = costs.adjusted(served.resolvedProvider(), CostCalculator.of(router.deployments().price(served).orElse(null), usage));
        return c == null ? null : c.total();
    }
}
