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
 * The non-chat call loop (embeddings, images, speech, transcription, moderation): resolution of the endpoint, typed
 * retries per target, then the fallback chain filtered to the targets that serve the endpoint. Moved out of
 * {@code LlmGateway} without behaviour change (round 261); the shared helpers come from {@link CallLoopSupport}.
 */
public final class NonChatCallLoop {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmRouter router;
    private final ProviderRegistry registry;
    private final FallbackChains fallbackChains;
    private final RoutingMetrics metrics;
    private final RetryPolicy retryPolicy;
    private final Cooldowns cooldowns;
    private final LlmGateway.Sleeper sleeper;
    private final DoubleSupplier random;
    private final CallLoopSupport support;

    NonChatCallLoop(LlmRouter router, ProviderRegistry registry, FallbackChains fallbackChains, RoutingMetrics metrics,
            RetryPolicy retryPolicy, Cooldowns cooldowns, LlmGateway.Sleeper sleeper, DoubleSupplier random,
            CallLoopSupport support) {
        this.router = router;
        this.registry = registry;
        this.fallbackChains = fallbackChains;
        this.metrics = metrics;
        this.retryPolicy = retryPolicy;
        this.cooldowns = cooldowns;
        this.sleeper = sleeper;
        this.random = random;
        this.support = support;
    }

    /**
     * Resolves a non-chat call. Nothing requested: first adapter with the capability. Only a provider:
     * that provider (model stays as requested). A model (with or without provider): full router
     * resolution (aliases, provider/model, default chain).
     */
    private ProviderResolution resolveOp(String provider, String model, LlmCapability cap, Set<String> tags) {
        boolean noModel = model == null || model.isBlank();
        if (noModel) {
            LlmProviderAdapter a = resolveByProvider(provider, cap);
            return new ProviderResolution(a, a.providerId(), null);
        }
        ProviderResolution r = router.resolve(provider, model, tags);
        if (!router.deployments().serves(r.resolvedProvider(), cap)) {
            // the picked deployment excludes this endpoint: take the first sibling of the group that serves it
            r = router.deployments().siblings(r, tags).stream()
                    .filter(x -> router.deployments().serves(x.resolvedProvider(), cap)).findFirst()
                    .orElseThrow(() -> new UnsupportedOperationException(
                            "No deployment of the group serves endpoint " + cap));
        }
        if (!r.adapter().supports(cap)) {
            throw new UnsupportedOperationException(
                    "Provider '" + r.resolvedProvider() + "' does not support " + cap);
        }
        return r;
    }

    /**
     * Generic call loop for the non-chat operations: typed retries per target, then the regular
     * fallback chain filtered to targets that support {@code cap}. Throws the first typed failure.
     */
    <R> R callOp(LlmCapability cap, String provider, String model, java.util.function.Function<ProviderResolution, R> invoke) {
        return callOpMeta(cap, provider, model, invoke).value();
    }

    /** Result of a non-chat call with the routing facts that the HTTP layer exposes as headers. */
    public record OpResult<R>(R value, String servedBy, int fallbackDepth, int retries, List<String> attempted,
            String group, long durationMs, String cacheKey) {
        public OpResult(R value, String servedBy, int fallbackDepth, int retries, List<String> attempted,
                String group, long durationMs) {
            this(value, servedBy, fallbackDepth, retries, attempted, group, durationMs, null);
        }

        public OpResult(R value, String servedBy, int fallbackDepth, int retries, List<String> attempted) {
            this(value, servedBy, fallbackDepth, retries, attempted, null, 0, null);
        }

        /** The same result tagged with the response-cache key of the call (header {@code x-llmate-cache-key}). */
        public OpResult<R> withCacheKey(String key) {
            return new OpResult<>(value, servedBy, fallbackDepth, retries, attempted, group, durationMs, key);
        }
    }

    <R> OpResult<R> callOpMeta(LlmCapability cap, String provider, String model, java.util.function.Function<ProviderResolution, R> invoke) {
        return callOpMeta(cap, provider, model, null, null, invoke);
    }

    /** As above; {@code numRetries} (nullable) overrides the retry budget of every hop for this call. */
    <R> OpResult<R> callOpMeta(LlmCapability cap, String provider, String model, Integer numRetries,
                               java.util.function.Function<ProviderResolution, R> invoke) {
        return callOpMeta(cap, provider, model, numRetries, null, invoke);
    }

    /** As above with a per-request timeout in seconds ({@code null} = adapter's own timeouts). */
    <R> OpResult<R> callOpMeta(LlmCapability cap, String provider, String model, Integer numRetries, Double timeout,
                               java.util.function.Function<ProviderResolution, R> invoke) {
        return callOpMeta(cap, provider, model, numRetries, timeout, Set.of(), invoke);
    }

    /** As above with routing tags (empty: configured default tags only) restricting the pick of a model group. */
    <R> OpResult<R> callOpMeta(LlmCapability cap, String provider, String model, Integer numRetries, Double timeout,
                               Set<String> tags, java.util.function.Function<ProviderResolution, R> invoke) {
        return callOpMeta(cap, provider, model, numRetries, timeout, tags, null, invoke);
    }

    /**
     * As above with a session id: the session is pinned to the deployment that served it and goes back to it while the pin
     * lives (same affinity rules as chat; no effect without a model group or with an explicit provider).
     */
    <R> OpResult<R> callOpMeta(LlmCapability cap, String provider, String model, Integer numRetries, Double timeout,
                               Set<String> tags, String sessionId, java.util.function.Function<ProviderResolution, R> invoke) {
        Duration limit = LlmGateway.secondsToDuration(timeout);
        Integer override = numRetries == null ? null : Math.max(0, numRetries);
        router.admitOp(provider, model, timeout, tags);
        ProviderResolution primary = resolveOp(provider, model, cap, router.effectiveTags(tags));
        String pinSession = sessionId == null || sessionId.isBlank() || provider != null || model == null
                || !router.deployments().isGroup(model) ? null : sessionId.trim();
        if (pinSession != null && router.deployments().affinityKindEnabled(model, "session")) {
            ProviderResolution pinnedTo = router.deployments().pinned(model, pinSession,
                    cooldowns::isCoolingDown, router.effectiveTags(tags)).orElse(null);
            if (pinnedTo != null && router.deployments().serves(pinnedTo.resolvedProvider(), cap)
                    && pinnedTo.adapter().supports(cap)) {
                primary = pinnedTo;
            }
        } else {
            pinSession = null;
        }
        final String pinKey = pinSession;
        List<String> keys = new ArrayList<>();
        if (model != null && !model.isBlank()) {
            keys.add(model);
        }
        keys.add(primary.describe());
        if (primary.resolvedModel() != null) {
            keys.add(primary.resolvedModel());
        }
        String group = model != null && !model.isBlank() ? model : primary.describe();
        Set<String> attempted = new LinkedHashSet<>();
        long opStart = System.currentTimeMillis();
        int fallbackDepth = 0;
        int[] retries = new int[1];
        boolean[] repick = new boolean[1];
        Set<String> effTags = router.effectiveTags(tags);
        java.util.function.Predicate<ProviderResolution> usable =
                r -> r.adapter().supports(cap) && router.deployments().serves(r.resolvedProvider(), cap);
        log.debug("LLMate {} -> {}", cap, primary.describe());
        try {
            LlmException cooled = support.cooledPrimary(attempted, keys, primary, usable, effTags);
            if (cooled != null) {
                throw cooled;
            }
            R v = opWithRetries(group, keys, attempted, primary, invoke, retries, override, limit, effTags, usable, repick);
            support.logOpDecision(cap, group, keys, primary, attempted, primary.describe(), 0, retries[0], null);
            if (pinKey != null) {
                router.deployments().pin(model, pinKey, primary);
            }
            return new OpResult<>(v, primary.describe(), 0, retries[0], List.copyOf(attempted), group,
                    System.currentTimeMillis() - opStart);
        } catch (LlmException first) {
            ProviderResolution from = primary;
            for (ProviderResolution next : support.failoverTargets(first.failureKind(), keys, primary,
                    attempted, usable, router.effectiveTags(tags))) {
                boolean rp = repick[0] && next.group() != null && next.group().equals(from.group());
                repick[0] = false;
                if (!rp && fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                if (rp) {
                    log.warn("LLMate {} re-pick: {} -> {} (no wait)", cap, from.describe(), next.describe());
                } else {
                    fallbackDepth++;
                    metrics.fallback(from.describe(), next.describe(), from.group(), first.failureKind());
                    log.warn("LLMate {} fallback #{}: {} -> {}", cap, fallbackDepth, from.describe(), next.describe());
                }
                try {
                    R r = opWithRetries(group, keys, attempted, next, invoke, retries, override, limit, effTags, usable, repick);
                    metrics.served(next.describe(), next.group(), fallbackDepth);
                    support.logOpDecision(cap, group, keys, primary, attempted, next.describe(), fallbackDepth, retries[0], null);
                    if (pinKey != null) {
                        router.deployments().pin(model, pinKey, next);
                    }
                    return new OpResult<>(r, next.describe(), fallbackDepth, retries[0], List.copyOf(attempted), group,
                            System.currentTimeMillis() - opStart);
                } catch (LlmException hop) {
                    first.addSuppressed(hop);
                    from = next;
                }
            }
            support.logOpDecision(cap, group, keys, primary, attempted, null, fallbackDepth, retries[0], first);
            throw first;
        }
    }

    private <R> R opWithRetries(String group, List<String> keys, Set<String> attempted, ProviderResolution target,
            java.util.function.Function<ProviderResolution, R> invoke, int[] totalRetries, Integer override,
            Duration limit, Set<String> effTags, java.util.function.Predicate<ProviderResolution> usable,
            boolean[] repick) {
        attempted.add(target.describe());
        support.checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            metrics.attempt(target.describe());
            try {
                Duration callLimit = limit != null ? limit : support.defaultTimeout(target);
                R r = support.measured(target, () -> CallLoopSupport.withTimeout(target.resolvedProvider(), callLimit, () -> invoke.apply(target)));
                cooldowns.onSuccess(target.describe());
                if (retriesDone == 0 && attempted.size() == 1) {
                    metrics.served(target.describe(), target.group(), 0);
                }
                return r;
            } catch (RuntimeException ex) {
                if (CallLoopSupport.isCallerError(ex)) {
                    throw ex;
                }
                LlmException failure = support.classify(target.resolvedProvider(), ex);
                metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
                cooldowns.onFailure(target.describe(), failure);
                RetryPolicy.Context ctx = RetryPolicy.Context.single(
                        fallbackChains.hasContextWindowChain(keys),
                        fallbackChains.hasContentPolicyChain(keys),
                        fallbackChains.hasRegularChain(keys));
                int budget = support.retryBudget(override, target, group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, ctx)) {
                    if (support.immediateRepick(target, failure, support.hasFreeSibling(target, attempted, effTags, usable))) {
                        totalRetries[0]++;
                        repick[0] = true;
                        throw failure;
                    }
                    Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                    metrics.retry(target.resolvedProvider(), target.group(), failure.failureKind());
                    metrics.retryWait(target.resolvedProvider(), target.group(), failure.failureKind(), wait);
                    try {
                        sleeper.sleep(wait);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw failure;
                    }
                    retriesDone++;
                    totalRetries[0]++;
                    continue;
                }
                throw failure;
            }
        }
    }

    private LlmProviderAdapter resolveByProvider(String providerId, LlmCapability required) {
        if (providerId == null || providerId.isBlank()) {
            // Find first adapter with the required capability
            return registry.all().stream()
                    .filter(a -> a.supports(required))
                    .findFirst()
                    .orElseThrow(() -> new com.llmate.exception.LlmNoProviderFoundException(
                            "(none)", "No provider found with capability: " + required));
        }
        LlmProviderAdapter adapter = registry.find(providerId)
                .orElseThrow(() -> new com.llmate.exception.LlmNoProviderFoundException(
                        providerId, "Provider not registered: " + providerId));
        if (!adapter.supports(required)) {
            throw new UnsupportedOperationException(
                    "Provider '" + providerId + "' does not support " + required);
        }
        return adapter;
    }
}
