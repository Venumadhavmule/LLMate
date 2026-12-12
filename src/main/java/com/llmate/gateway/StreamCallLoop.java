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
import com.llmate.routing.MockFailures;
import java.util.Collections;
import java.util.Map;
import reactor.core.publisher.Flux;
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
 * The streaming call loop: one {@link StreamRun} per request walks the attempts (first-chunk and idle timeouts,
 * retries before content, mid-stream fallback rules), feeds the deployment counters and cost at completion, and
 * stores the stream in the response cache when it completes as text. Moved out of {@code LlmGateway} without
 * behaviour change (round 265); the shared helpers come from {@link CallLoopSupport}.
 */
public final class StreamCallLoop {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmRouter router;
    private final LlmateProperties props;
    private final RoutingMetrics metrics;
    private final Cooldowns cooldowns;
    private final RetryPolicy retryPolicy;
    private final FallbackChains fallbackChains;
    private final DoubleSupplier random;
    private final CallLoopSupport support;
    private final TargetPreparation targets;
    private final CostService costs;
    private final java.util.function.Supplier<com.llmate.cache.ResponseCache<LlmChatResponse>> responseCache;

    StreamCallLoop(LlmRouter router, LlmateProperties props, RoutingMetrics metrics, Cooldowns cooldowns,
            RetryPolicy retryPolicy, FallbackChains fallbackChains, DoubleSupplier random, CallLoopSupport support,
            TargetPreparation targets,
            CostService costs, java.util.function.Supplier<com.llmate.cache.ResponseCache<LlmChatResponse>> responseCache) {
        this.router = router;
        this.props = props;
        this.metrics = metrics;
        this.cooldowns = cooldowns;
        this.retryPolicy = retryPolicy;
        this.fallbackChains = fallbackChains;
        this.random = random;
        this.support = support;
        this.targets = targets;
        this.costs = costs;
        this.responseCache = responseCache;
    }

    /** Idle-gap timeout: request {@code stream_idle_timeout}, else the deployment's, else the router's. */
    private Duration effectiveStreamIdleTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = LlmGateway.streamIdleTimeoutOverride(routed);
        if (d != null) {
            return d;
        }
        d = router.deployments().streamIdleTimeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getStreamIdleTimeout();
    }

    /** First-chunk timeout: request {@code stream_timeout} / {@code timeout}, else the deployment's, else the router's. */
    private Duration effectiveStreamTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = LlmGateway.streamTimeoutOverride(routed);
        if (d != null) {
            return d;
        }
        d = router.deployments().streamTimeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getStreamTimeout();
    }

    /** Passes the chunks through and, when the stream completes as plain text, stores it as a chat response. */
    Flux<LlmStreamChunk> recordForCache(Flux<LlmStreamChunk> flux, StreamRun run, String key,
                                                com.llmate.cache.CacheControls cc) {
        return Flux.defer(() -> {
            StringBuilder text = new StringBuilder();
            boolean[] tools = {false};
            String[] meta = new String[3];
            return flux.doOnNext(c -> {
                if (c.getToolCalls() != null && !c.getToolCalls().isEmpty()) {
                    tools[0] = true;
                }
                if (c.getDeltaContent() != null) {
                    text.append(c.getDeltaContent());
                }
                if (c.getId() != null) {
                    meta[0] = c.getId();
                }
            }).doOnComplete(() -> {
                ProviderResolution served = run.lastTarget;
                if (tools[0] || text.length() == 0 || served == null) {
                    return;
                }
                LlmChatResponse r = new LlmChatResponse(meta[0], served.resolvedProvider(), served.resolvedModel(),
                        List.of(new com.llmate.model.LlmChoice(0, LlmMessage.assistant(text.toString()), "stop")),
                        run.usage, java.time.Instant.now());
                responseCache.get().put(key, r, cc.ttl() != null ? cc.ttl() : props.getCache().getTtl());
            });
        });
    }

    /** A cached response as stream chunks: the text in one chunk, then the final one with the usage. */
    static List<LlmStreamChunk> replayChunks(LlmChatResponse r) {
        Map<String, Object> hit = Map.of("cacheHit", true);
        return List.of(
                new LlmStreamChunk(r.getId(), r.getProvider(), r.getModel(), r.firstContent(), false, null, hit),
                new LlmStreamChunk(r.getId(), r.getProvider(), r.getModel(), "", true, r.getUsage(), hit));
    }

    /** DEBUG decision line for a streaming call (same format as the blocking one). */
    void logStreamDecision(LlmGateway.CallState st, ProviderResolution primary, ProviderResolution served,
                                   LlmException error, com.llmate.model.LlmUsage usage) {
        if (error == null) {
            router.rePin(st.processed, served, usage);
        }
        support.logDecision(st, primary, served, error, usage);
    }

    /**
     * Last event of a stream (opt-in): the routing outcome that blocking calls send as headers, which a stream cannot
     * because its headers go out before the serving target is known. Empty delta, under {@code providerOptions.routing}.
     */
    LlmStreamChunk routingChunk(LlmGateway.CallState st, StreamRun run, long started) {
        ProviderResolution served = run.lastTarget;
        Map<String, Object> routing = new java.util.LinkedHashMap<>();
        routing.put("servedBy", served == null ? null : served.describe());
        routing.put("modelGroup", st.group);
        routing.put("attempted", List.copyOf(st.attempted));
        routing.put("retries", st.retries);
        routing.put("fallbackDepth", st.fallbackDepth);
        routing.put("durationMs", System.currentTimeMillis() - started);
        if (!st.candidates.isEmpty()) {
            routing.put("candidates", st.candidates);
        }
        if (run.usage != null) {
            routing.put("usage", Map.of("promptTokens", run.usage.getPromptTokens(),
                    "completionTokens", run.usage.getCompletionTokens(), "totalTokens", run.usage.getTotalTokens()));
            var c = settleStreamCost(st, run);
            routing.put("cost", c == null ? null : c.total());
            Double saved = costs.savingsOf(st.processed, run.usage, c == null ? null : c.total());
            if (saved != null) {
                routing.put("savings", saved);
            }
        }
        return LlmStreamChunk.builder().deltaContent("").provider(served == null ? null : served.resolvedProvider())
                .model(served == null ? null : served.resolvedModel())
                .providerOptions(Map.of("routing", routing)).build();
    }

    /**
     * Cost of a finished stream, recorded once against the target that served it (cost metrics, deployment, tenant and
     * tag budgets). Called on completion, whether or not the routing summary goes out.
     */
    CostCalculator.Cost settleStreamCost(LlmGateway.CallState st, StreamRun run) {
        ProviderResolution served = run.lastTarget;
        if (served == null || run.usage == null) {
            return null;
        }
        var c = costs.adjusted(served.resolvedProvider(), CostService.computed(router.deployments().price(served).orElse(null), run.usage));
        if (c != null) {
            metrics.cost(served.resolvedProvider(), served.resolvedModel(), c.total(), st.processed.getTenantId());
            costs.recordSpend(served, c.total());
            costs.recordRequestSpend(st.processed, c.total());
        }
        return c;
    }

    /** State and recursion of one streaming request. */
    final class StreamRun {
        private final LlmGateway.CallState st;
        private final StringBuilder emitted = new StringBuilder();
        private volatile boolean contentSent;
        private LlmException firstError;
        /** Target of the latest attempt: the one that served the stream when it completes. */
        volatile ProviderResolution lastTarget;
        /** Usage reported by the final chunk of the serving target (null when the provider reports none). */
        volatile com.llmate.model.LlmUsage usage;

        StreamRun(LlmGateway.CallState st) {
            this.st = st;
        }

        Flux<LlmStreamChunk> attempt(ProviderResolution target, int retriesDone) {
            return Flux.defer(() -> {
                st.attempted.add(target.describe());
                lastTarget = target;
                log.debug("LLMate stream [target={} retry={}] ", target.describe(), retriesDone);
                LlmChatRequest base = st.processed;
                if (emitted.length() > 0) {
                    List<LlmMessage> msgs = new ArrayList<>(base.getMessages());
                    msgs.add(LlmMessage.assistant(emitted.toString()));
                    base = base.withProviderAndModel(base.getProvider(), base.getModel());
                    base.setMessages(msgs);
                }
                LlmChatRequest routed = targets.prepare(st.attempted, target, base);
                int attemptNo = st.attempts.getAndIncrement();
                if (props.getTesting().isMocksEnabled()) {
                    Optional<LlmException> mock = MockFailures.forAttempt(routed, target.resolvedProvider(),
                            attemptNo);
                    if (mock.isPresent()) {
                        return Flux.<LlmStreamChunk>error(mock.get());
                    }
                }
                if (!router.deployments().streamUsage(target.resolvedProvider())) {
                    Map<String, Object> o = new java.util.HashMap<>(routed.getProviderOptions());
                    o.put("stream_usage", false);
                    routed.setProviderOptions(o);
                }
                Flux<LlmStreamChunk> upstream = target.adapter().chatStream(routed);
                Duration firstChunkLimit = effectiveStreamTimeout(target, routed);
                if (firstChunkLimit != null) {
                    // bounds the wait for the FIRST chunk only; later gaps are not limited
                    upstream = upstream.timeout(reactor.core.publisher.Mono.delay(firstChunkLimit),
                            c -> reactor.core.publisher.Mono.never())
                            .onErrorMap(java.util.concurrent.TimeoutException.class,
                                    e -> new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                                            "No stream chunk after " + firstChunkLimit.toMillis() + " ms", 408));
                }
                Duration idleLimit = effectiveStreamIdleTimeout(target, routed);
                if (idleLimit != null) {
                    // maximum silence between two chunks (also applies before the first one)
                    upstream = upstream.timeout(idleLimit)
                            .onErrorMap(java.util.concurrent.TimeoutException.class,
                                    e -> new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                                            "No stream chunk for " + idleLimit.toMillis() + " ms", 408));
                }
                var stats = router.deployments().stats();
                String statKey = target.describe();
                long t0 = System.nanoTime();
                long[] firstChunkMs = { -1 };
                var reservation = new com.llmate.routing.DeploymentStats.Reservation[1];
                var claim = new com.llmate.routing.DeploymentStats.TokenClaim[1];
                upstream = upstream.doOnSubscribe(x -> {
                            metrics.attempt(statKey);
                            var adm = support.admitAttempt(target, routed);
                            reservation[0] = adm.reservation();
                            claim[0] = adm.claim();
                        })
                        .doOnNext(c -> {
                            if (firstChunkMs[0] < 0) {
                                firstChunkMs[0] = (System.nanoTime() - t0) / 1_000_000;
                            }
                            if (c.getUsage() != null && c.getUsage().getTotalTokens() > 0) {
                                // stream tokens count for tpm / usage-based routing and for the cost
                                usage = c.getUsage();
                                stats.settleUsage(statKey, claim[0], c.getUsage());
                                if (reservation[0] != null) {
                                    reservation[0].settle(c.getUsage().getTotalTokens());
                                } else {
                                    stats.addTokens(statKey, c.getUsage().getTotalTokens());
                                }
                            }
                        })
                        .doOnError(err -> {
                            double pen = props.getRouting().getStrategyArgs().getOrDefault("timeout-penalty-ms", 60_000.0);
                            if (pen > 0 && err instanceof LlmException pe
                                    && pe.failureKind() == com.llmate.exception.LlmFailureKind.TIMEOUT) {
                                firstChunkMs[0] = (long) pen;
                            }
                        })
                        .doFinally(sig -> {
                            if (reservation[0] != null) {
                                if (sig == reactor.core.publisher.SignalType.ON_COMPLETE) {
                                    reservation[0].keep(); // success without a usage chunk: the estimate stands
                                }
                                reservation[0].settle(0); // no-op once settled; refunds a failed or cancelled stream
                            }
                            if (claim[0] != null) {
                                if (sig == reactor.core.publisher.SignalType.ON_COMPLETE) {
                                    claim[0].settle(null); // no usage chunk: the estimates stand
                                }
                                claim[0].refund(); // no-op once settled; refunds a failed or cancelled stream
                            }
                            stats.end(statKey, firstChunkMs[0]);
                            if (sig == reactor.core.publisher.SignalType.ON_COMPLETE) {
                                metrics.deploymentLatency(statKey, firstChunkMs[0], true);
                            }
                        });
                return upstream.doOnComplete(() -> cooldowns.onSuccess(target.describe())).doOnNext(chunk -> {
                    String d = chunk.getDeltaContent();
                    if (d != null && !d.isEmpty()) {
                        contentSent = true;
                        emitted.append(d);
                    }
                });
            }).onErrorResume(ex -> onFailure(target, retriesDone, ex));
        }

        private Flux<LlmStreamChunk> onFailure(ProviderResolution target, int retriesDone, Throwable ex) {
            if (CallLoopSupport.isCallerError(ex)) {
                return Flux.error(ex);
            }
            LlmException failure = support.classify(target.resolvedProvider(), ex);
            metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
            cooldowns.onFailure(target.describe(), failure);
            log.warn("Stream failure on {} ({}): {}", target.describe(), failure.failureKind(),
                    failure.getMessage());

            boolean repick = false;
            if (!contentSent) {
                int budget = support.retryBudget(st.retriesOverride, target, st.group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, support.retryContext(st))) {
                    if (support.immediateRepick(target, failure, support.hasFreeSibling(target, st.attempted, router.effectiveTags(st.processed), null))) {
                        st.retries++;
                        repick = true;
                    } else {
                        Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                        metrics.retry(target.resolvedProvider(), target.group(), failure.failureKind());
                        metrics.retryWait(target.resolvedProvider(), target.group(), failure.failureKind(), wait);
                        st.retries++;
                        return attempt(target, retriesDone + 1).delaySubscription(wait);
                    }
                }
            } else if (!props.getRouting().isMidStreamFallback()) {
                return Flux.error(failure);
            }

            return failover(target, failure, repick);
        }

        /** The primary was skipped because it is cooling down: straight to the fallback chain. */
        Flux<LlmStreamChunk> skipCooled(ProviderResolution primary, LlmException cooled) {
            return Flux.defer(() -> {
                lastTarget = primary;
                return failover(primary, cooled, false);
            });
        }

        private Flux<LlmStreamChunk> failover(ProviderResolution target, LlmException failure, boolean repick) {
            if (firstError == null) {
                firstError = failure;
            } else {
                firstError.addSuppressed(failure);
            }
            // after content was sent, the next target continues from the partial text as an assistant prefix
            java.util.function.Predicate<ProviderResolution> usable = targets.chatUsable(targets.capable(st.processed));
            if (contentSent) {
                java.util.function.Predicate<ProviderResolution> base = usable;
                usable = t -> router.deployments().canTakeAssistantPrefill(t.resolvedProvider()) && (base == null || base.test(t));
            }
            for (ProviderResolution nx : support.failoverTargets(firstError.failureKind(), st.keys, target,
                    st.attempted, usable, router.effectiveTags(st.processed))) {
                if (repick && nx.group() != null && nx.group().equals(target.group())) {
                    log.warn("LLMate stream re-pick: {} -> {} after {} (no wait)", target.describe(), nx.describe(),
                            failure.failureKind());
                    return attempt(nx, 0);
                }
                if (st.fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                st.fallbackDepth++;
                metrics.fallback(target.describe(), nx.describe(), target.group(), firstError.failureKind());
                LlmStreamChunk marker = LlmStreamChunk.builder()
                        .deltaContent("")
                        .provider(nx.resolvedProvider())
                        .model(nx.resolvedModel())
                        .providerOptions(Collections.singletonMap("fallback_notice",
                                "Primary provider unavailable — switched to " + nx.resolvedProvider()))
                        .build();
                return Flux.just(marker).concatWith(attempt(nx, 0));
            }
            return Flux.error(firstError);
        }
    }
}
