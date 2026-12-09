package com.llmate.gateway;

import com.llmate.filter.LlmRequestFilter;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.routing.ClientHeaders;
import com.llmate.routing.ContextWindowCheck;
import com.llmate.routing.Cooldowns;
import com.llmate.routing.FallbackChains;
import com.llmate.routing.MockFailures;
import com.llmate.routing.CostCalculator;
import com.llmate.routing.Deployment;
import com.llmate.routing.RetryPolicy;
import com.llmate.routing.RoutingMetrics;
import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.config.LlmateProperties;
import com.llmate.memory.LlmChatMemoryService;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.LlmRouter;
import com.llmate.routing.ProviderResolution;
import com.llmate.routing.RoutingDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;

/**
 * The primary entry point for all LLM operations in LLMate.
 *
 * <p>
 * Inject this bean wherever you need AI capabilities:
 * 
 * <pre>
 * {@literal @}Autowired
 * private LlmGateway gateway;
 *
 * // -- Blocking chat --
 * String answer = gateway.chat(
 *     LlmChatRequest.builder()
 *         .model("fast")
 *         .systemMessage("You are a Java expert.")
 *         .userMessage("What is a record in Java 21?")
 *         .build()
 * ).firstContent();
 *
 * // -- Streaming (Server-Sent Events) --
 * Flux{@literal <}String{@literal >} tokens = gateway.chatStream(request)
 *     .filter(chunk -> !chunk.finished())
 *     .map(LlmStreamChunk::deltaContent);
 *
 * // -- Embeddings --
 * float[] vector = gateway.embed(LlmEmbeddingRequest.single("openai", "text-embedding-3-small", "Hello"))
 *     .firstEmbedding();
 *
 * // -- Image generation --
 * LlmImageResponse img = gateway.generateImage(LlmImageRequest.of("openai", "a cat in space"));
 *
 * // -- Audio transcription --
 * LlmTranscriptionResponse tx = gateway.transcribe(LlmTranscriptionRequest.of("openai", audioResource));
 *
 * // -- Text-to-speech --
 * LlmTtsResponse tts = gateway.textToSpeech(LlmTtsRequest.of("openai", "Hello world"));
 *
 * // -- Moderation --
 * LlmModerationResponse mod = gateway.moderate(LlmModerationRequest.of("openai", "some text"));
 * </pre>
 *
 * <h3>Execution pipeline:</h3>
 * <ol>
 * <li>All {@link LlmRequestFilter#preProcess} run in order</li>
 * <li>{@link LlmRouter} resolves provider + model</li>
 * <li>The call loop runs the provider call with the router's {@link RetryPolicy} (typed retries,
 * backoff, Retry-After) and fails over through the configured fallback chains</li>
 * <li>{@link LlmProviderAdapter#chat} (or stream/embed/image/audio/moderate) is
 * invoked</li>
 * <li>All {@link LlmRequestFilter#postProcess} run in order</li>
 * </ol>
 */
@Component
public class LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmRouter router;
    private final ProviderRegistry registry;
    private final List<LlmRequestFilter> filters;
    private final LlmChatMemoryService memory;
    private final LlmateProperties props;
    private final RetryPolicy retryPolicy;
    private final FallbackChains fallbackChains;
    private final RoutingMetrics metrics;
    private final Sleeper sleeper;
    private final DoubleSupplier random;
    private final ContextWindowCheck contextWindow;
    private final Cooldowns cooldowns;
    private volatile com.llmate.cache.ResponseCache<LlmChatResponse> responseCache;
    private volatile com.llmate.cache.ResponseCache<float[]> embeddingCache;
    private volatile com.llmate.cache.ResponseCache<LlmModerationResponse> moderationCache;
    private volatile com.llmate.cache.ResponseCache<LlmImageResponse> imageCache;
    private volatile com.llmate.cache.ResponseCache<LlmTtsResponse> ttsCache;
    private com.llmate.routing.HealthChecker healthChecker;
    private com.llmate.routing.ModelCatalogRefresher catalogRefresher;

    /**
     * With {@code llmate.cache.type=store} the response caches live in the shared store (Redis...) instead of the process,
     * so every instance serves what any instance computed. Called by Spring when a store bean exists.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void useSharedStore(com.llmate.store.SharedStore store) {
        var sc = props.getStore();
        if (store != null && !"memory".equalsIgnoreCase(sc.getType())) {
            if (sc.isUseCooldowns()) {
                cooldowns.useSharedStore(store, sc.getReadThrottle());
            }
            if (sc.isUseSpend()) {
                router.deployments().budgets().useSharedStore(store, sc.getSyncInterval(), sc.getReadThrottle());
            }
            if (sc.isUseHealth() && healthChecker != null) {
                healthChecker.useSharedStore(store);
            }
            if (sc.isUseQueue()) {
                router.admission().useSharedStore(store);
            }
            if (sc.isUsePins()) {
                router.deployments().useSharedPins(store);
            }
            if (sc.isUseUsage()) {
                router.deployments().stats().useSharedStore(store, sc.getSyncInterval(), sc.getReadThrottle());
            }
        }
        if (store == null || !props.getCache().isEnabled() || !"store".equalsIgnoreCase(props.getCache().getType())) {
            return;
        }
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        int max = props.getCache().getMaxEntryChars();
        this.responseCache = new com.llmate.cache.StoreBackedResponseCache<>(store, mapper, LlmChatResponse.class, "cache:chat:", max, System::currentTimeMillis);
        this.embeddingCache = new com.llmate.cache.StoreBackedResponseCache<>(store, mapper, float[].class, "cache:emb:", max, System::currentTimeMillis);
        this.moderationCache = new com.llmate.cache.StoreBackedResponseCache<>(store, mapper, LlmModerationResponse.class, "cache:mod:", max, System::currentTimeMillis);
        this.imageCache = new com.llmate.cache.StoreBackedResponseCache<>(store, mapper, LlmImageResponse.class, "cache:img:", max, System::currentTimeMillis);
        this.ttsCache = new com.llmate.cache.StoreBackedResponseCache<>(store, mapper, LlmTtsResponse.class, "cache:tts:", max, System::currentTimeMillis);
    }

    /** Blocking sleep, injectable so tests do not wait. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LlmGateway(LlmRouter router,
            ProviderRegistry registry,
            List<LlmRequestFilter> filters,
            LlmChatMemoryService memory,
            LlmateProperties props,
            RetryPolicy retryPolicy,
            RoutingMetrics metrics) {
        this(router, registry, filters, memory, props, retryPolicy, metrics,
                d -> Thread.sleep(d.toMillis()), () -> ThreadLocalRandom.current().nextDouble());
    }

    /** Full constructor (tests inject a no-op sleeper and a deterministic random source). */
    public LlmGateway(LlmRouter router,
            ProviderRegistry registry,
            List<LlmRequestFilter> filters,
            LlmChatMemoryService memory,
            LlmateProperties props,
            RetryPolicy retryPolicy,
            RoutingMetrics metrics,
            Sleeper sleeper,
            DoubleSupplier random) {
        this.router = router;
        this.registry = registry;

        // Sort filters by order() -- runs lowest first
        List<LlmRequestFilter> sorted = new ArrayList<>(filters);
        Collections.sort(sorted);
        this.filters = Collections.unmodifiableList(sorted);

        this.memory = memory;
        this.props = props;
        this.retryPolicy = retryPolicy;
        this.fallbackChains = router.fallbackChains();
        this.metrics = metrics;
        this.sleeper = sleeper;
        this.random = random;
        this.cooldowns = new Cooldowns(props);
        this.cooldowns.setCooldownListener(metrics::cooldown);
        router.setComplexityListener(metrics::complexity);
        router.setComplexityClassifier(this::classifyComplexity);
        this.responseCache = props.getCache().isEnabled()
                ? new com.llmate.cache.InMemoryResponseCache<LlmChatResponse>(props.getCache().getMaxEntries(),
                        System::currentTimeMillis, LlmChatResponse::copy)
                : null;
        this.embeddingCache = props.getCache().isEnabled()
                ? new com.llmate.cache.InMemoryResponseCache<float[]>(props.getCache().getMaxEntries() * 10,
                        System::currentTimeMillis, float[]::clone)
                : null;
        this.moderationCache = props.getCache().isEnabled()
                ? new com.llmate.cache.InMemoryResponseCache<LlmModerationResponse>(props.getCache().getMaxEntries(),
                        System::currentTimeMillis, m -> new LlmModerationResponse(m.getProvider(), m.getModel(),
                                m.isFlagged(), m.getCategories(), m.getScores()))
                : null;
        this.imageCache = props.getCache().isEnabled()
                ? new com.llmate.cache.InMemoryResponseCache<LlmImageResponse>(props.getCache().getMaxEntries(),
                        System::currentTimeMillis, i -> new LlmImageResponse(i.getProvider(), i.getModel(),
                                i.getImages() == null ? null : new java.util.ArrayList<>(i.getImages()), i.getCreatedAt()))
                : null;
        this.ttsCache = props.getCache().isEnabled()
                ? new com.llmate.cache.InMemoryResponseCache<LlmTtsResponse>(props.getCache().getMaxEntries(),
                        System::currentTimeMillis, t -> new LlmTtsResponse(t.getProvider(), t.getModel(),
                                t.getAudio() == null ? null : t.getAudio().clone(), t.getFormat()))
                : null;
        router.setCoolingDownCheck(cooldowns::isCoolingDown);
        router.deployments().groups().forEach(g -> router.deployments().deployments(g)
                .forEach(d -> {
                    cooldowns.setKeyCooldown(d.id(), d.cooldownTime());
                    if (router.deployments().deployments(g).size() == 1) {
                        cooldowns.markSolo(d.id());
                    }
                }));
        // groups created on demand (implicit provider/model, wildcard patterns) are one-deployment groups from birth
        router.deployments().onDynamicDeployment(d -> {
            cooldowns.setKeyCooldown(d.id(), d.cooldownTime());
            cooldowns.markSolo(d.id());
        });
        metrics.bindCooldownGauges(cooldowns, router.deployments());
        if (props.getRouting().getQueue().isEnabled()) {
            metrics.bindQueueGauges(router.admission(), router.deployments().groups());
        }
        if (props.getRouting().getHealthCheck().isEnabled()) {
            healthChecker = new com.llmate.routing.HealthChecker(registry, cooldowns, props,
                    router.deployments()::healthCheckDisabled);
            healthChecker.chatProbeModels(id -> router.deployments().byId(id).map(ProviderResolution::resolvedModel).orElse(null));
            healthChecker.start();
        }
        String catalogUrl = props.getRouting().getModelCatalogUrl();
        if (catalogUrl != null && !catalogUrl.isBlank() && props.getRouting().isModelCatalogEnabled()) {
            catalogRefresher = new com.llmate.routing.ModelCatalogRefresher(router.deployments().catalog(), catalogUrl,
                    props.getRouting().getModelCatalogRefreshInterval());
            catalogRefresher.start();
        }
        this.contextWindow = new ContextWindowCheck(props.getRouting().getMaxInputTokens(),
                props.getRouting().getContextWindowTolerance(), router.deployments().catalog());

        log.info("LLMate Gateway initialized | filters={} retries(default)={} maxFallbacks={}",
                filters.size(), props.getRouting().getRetry().getNumRetries() != null
                        ? props.getRouting().getRetry().getNumRetries()
                        : props.getResilience().getRetryMaxAttempts() - 1,
                fallbackChains.maxFallbacks());
    }

    private static final java.util.concurrent.ExecutorService CLASSIFIER_EXECUTOR =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /** Asks the configured classifier model for a complexity tier, bounded by the classifier timeout; null when not configured. */
    private String classifyComplexity(String prompt) {
        var routing = props.getRouting();
        String model = routing.getComplexityClassifierModel();
        if (model == null || model.isBlank()) {
            return null;
        }
        var req = LlmChatRequest.builder().model(model.trim()).maxTokens(8).temperature(0.0)
                .systemMessage("Classify the difficulty of the user's request. Answer with exactly one word: simple, medium, complex or reasoning.")
                .userMessage(prompt == null || prompt.length() <= 4000 ? prompt : prompt.substring(0, 4000)).build();
        var f = java.util.concurrent.CompletableFuture.supplyAsync(() -> chat(req).firstContent(),
                CLASSIFIER_EXECUTOR);
        try {
            return f.get(routing.getComplexityClassifierTimeoutMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            throw new IllegalStateException("classifier timeout", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    /** One DEBUG line summarising the routing decision of a blocking or streaming chat call. */
    private void logDecision(CallState st, ProviderResolution primary, ProviderResolution served, LlmException error,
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

    /** Cost for the decision log only: no metric is recorded. */
    private Double debugCost(ProviderResolution served, com.llmate.model.LlmUsage usage) {
        if (served == null || usage == null) {
            return null;
        }
        var c = adjusted(served.resolvedProvider(), CostCalculator.of(router.deployments().price(served).orElse(null), usage));
        return c == null ? null : c.total();
    }

    /** One DEBUG line summarising the routing decision of a non-chat call. */
    private void logOpDecision(LlmCapability cap, String group, List<String> keys, ProviderResolution primary,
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
    private List<ProviderResolution> fallbackTargets(List<String> chain, Set<String> attempted,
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
    private List<ProviderResolution> failoverTargets(LlmFailureKind kind, List<String> keys, ProviderResolution primary,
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

    public LlmRouter router() {
        return router;
    }

    /** Background health checker, or null when {@code llmate.routing.health-check.enabled} is off. */
    public com.llmate.routing.HealthChecker healthChecker() {
        return healthChecker;
    }

    /** Failure memory (disabled unless {@code llmate.routing.cooldown.enabled}). */
    @jakarta.annotation.PreDestroy
    void stopHealthChecker() {
        if (healthChecker != null) {
            healthChecker.close();
        }
        if (catalogRefresher != null) {
            catalogRefresher.close();
        }
    }

    public Cooldowns cooldowns() {
        return cooldowns;
    }

    // -- Call-loop state ---------------------------------------------

    /** Mutable state of one request as it walks retries and fallbacks. */
    private static final class CallState {
        final LlmChatRequest processed;
        final List<String> keys;
        final String group;
        final Set<String> attempted = new LinkedHashSet<>();
        final AtomicInteger attempts = new AtomicInteger();
        int retries;
        int fallbackDepth;
        /** Set when a retryable failure was handed to a sibling deployment at once (counts as a retry, not a fallback). */
        boolean repick;
        /** Per-request {@code providerOptions.num_retries}, or null. */
        Integer retriesOverride;
        /** Pick-time status of the deployments of the group (key, status), when the decision is observed. */
        List<java.util.Map<String, String>> candidates = List.of();

        CallState(LlmChatRequest processed, List<String> keys, String group) {
            this.processed = processed;
            this.keys = keys;
            this.group = group;
            this.retriesOverride = retriesOverride(processed);
        }
    }

    /**
     * One blocking chat call, bounded by the optional per-request {@code providerOptions.timeout} (seconds, LiteLLM
     * {@code timeout}). Enforced by the gateway: the call runs on a virtual thread that is interrupted on expiry,
     * and the expiry is a typed TIMEOUT failure (retryable, fallback-eligible). Without the option the adapter's
     * own HTTP timeouts apply, as before.
     */
    private LlmChatResponse chatWithTimeout(ProviderResolution target, LlmChatRequest routed) {
        return measured(target, routed, () -> withTimeout(target.resolvedProvider(), effectiveTimeout(target, routed),
                () -> target.adapter().chat(routed)));
    }

    /** Timeout of one call: request {@code timeout}, else the deployment's, else {@code llmate.routing.timeout}, else null. */
    /** Retry budget: request value, else the deployment's {@code num-retries}, else the router policy. */
    private int retryBudget(Integer requestOverride, ProviderResolution target, String group, LlmException failure) {
        if (requestOverride != null) {
            return requestOverride;
        }
        Integer d = router.deployments().numRetriesOf(target.resolvedProvider());
        return d != null ? d : retryPolicy.budget(group, failure.failureKind());
    }

    private Duration effectiveTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = timeoutOverride(routed);
        return d != null ? d : defaultTimeout(target);
    }

    private Duration defaultTimeout(ProviderResolution target) {
        Duration d = router.deployments().timeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getTimeout();
    }

    /** Idle-gap timeout: request {@code stream_idle_timeout}, else the deployment's, else the router's. */
    private Duration effectiveStreamIdleTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = streamIdleTimeoutOverride(routed);
        if (d != null) {
            return d;
        }
        d = router.deployments().streamIdleTimeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getStreamIdleTimeout();
    }

    /** First-chunk timeout: request {@code stream_timeout} / {@code timeout}, else the deployment's, else the router's. */
    private Duration effectiveStreamTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = streamTimeoutOverride(routed);
        if (d != null) {
            return d;
        }
        d = router.deployments().streamTimeoutOf(target.resolvedProvider());
        return d != null ? d : props.getRouting().getStreamTimeout();
    }

    /** Counts the call as in flight on its deployment and records its latency when it succeeds. */
    private <T> T measured(ProviderResolution target, java.util.function.Supplier<T> call) {
        return measured(target, null, call);
    }

    /**
     * As above; with {@code routed} and a {@code tpm} cap on the deployment, the estimated tokens are reserved before
     * the call and replaced by the real usage after it (refunded when the call fails).
     */
    private <T> T measured(ProviderResolution target, LlmChatRequest routed, java.util.function.Supplier<T> call) {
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
    private com.llmate.routing.DeploymentStats.Admission admitAttempt(ProviderResolution target, LlmChatRequest routed) {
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
    private static <T> T withTimeout(String provider, Duration limit, java.util.function.Supplier<T> call) {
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

    /** Seconds (nullable, non-positive = none) to a duration. */
    static Duration secondsToDuration(Double sec) {
        return RequestOverrides.secondsToDuration(sec);
    }

    /** See {@link RequestOverrides#timeoutOverride}. */
    public static Duration timeoutOverride(LlmChatRequest r) {
        return RequestOverrides.timeoutOverride(r);
    }

    /** See {@link RequestOverrides#streamTimeoutOverride}. */
    public static Duration streamTimeoutOverride(LlmChatRequest r) {
        return RequestOverrides.streamTimeoutOverride(r);
    }

    /** See {@link RequestOverrides#streamIdleTimeoutOverride}. */
    public static Duration streamIdleTimeoutOverride(LlmChatRequest r) {
        return RequestOverrides.streamIdleTimeoutOverride(r);
    }

    /** See {@link RequestOverrides#retriesOverride}. */
    static Integer retriesOverride(LlmChatRequest r) {
        return RequestOverrides.retriesOverride(r);
    }

    private RetryPolicy.Context retryContext(CallState st) {
        return RetryPolicy.Context.single(
                fallbackChains.hasContextWindowChain(st.keys),
                fallbackChains.hasContentPolicyChain(st.keys),
                fallbackChains.hasRegularChain(st.keys));
    }

    /** Typed failure for anything an adapter or mock threw; caller errors are passed through. */
    private LlmException classify(String provider, Throwable ex) {
        return ProviderErrorClassifier.classify(provider, ex);
    }

    private static boolean isCallerError(Throwable ex) {
        return ex instanceof IllegalArgumentException || ex instanceof UnsupportedOperationException;
    }

    // -- Blocking Chat -----------------------------------------------

    /**
     * Synchronous (blocking) chat completion.
     *
     * <p>Order: filters -> route -> attempt (with typed retries and backoff) -> on failure walk the
     * fallback chain for the failure kind -> filters. Each fallback target gets its own retries.
     */
    public LlmChatResponse chat(LlmChatRequest request) {
        long start = System.currentTimeMillis();

        // 1. Pre-process through all filters
        LlmChatRequest processed = router.preRoute(applyPreProcessors(request));

        // 1b. Response cache (exact match)
        com.llmate.cache.CacheControls cc = com.llmate.cache.CacheControls.of(processed);
        String cacheKey = null;
        if (responseCache != null && cacheEnabledFor(cc)) {
            cacheKey = com.llmate.cache.CacheKeys.chatKey(processed,
                    cc.namespace() != null ? cc.namespace() : props.getCache().getNamespace());
            if (!cc.noCache()) {
                Optional<LlmChatResponse> hit = responseCache.get(cacheKey, cc.sMaxAge());
                if (hit.isPresent()) {
                    LlmChatResponse h = hit.get();
                    h.setCacheHit(true);
                    h.setCacheKey(cacheKey);
                    h.setCost(0.0);
                    h.setDurationMs(System.currentTimeMillis() - start);
                    metrics.cache(true, processed.getModel());
                    return h;
                }
                metrics.cache(false, processed.getModel());
            }
        }

        // 2. Route to a concrete provider + model (waits in the group's queue first when it is enabled)
        checkRequestBudget(processed);
        router.admit(processed);
        ProviderResolution primary = capablePrimary(processed, router.resolve(processed));
        List<String> keys = router.lookupKeys(processed, primary);
        CallState st = new CallState(processed, keys,
                processed.getModel() != null ? processed.getModel() : primary.describe());
        log.debug("LLMate -> {}", primary.describe());
        boolean withDetails = includeRouting(processed);
        List<java.util.Map<String, String>> pickCandidates = withDetails || log.isDebugEnabled() || metrics.hasListeners()
                ? annotated(processed, router.candidatesOf(processed, primary)) : null;
        if (pickCandidates != null) {
            st.candidates = pickCandidates;
        }
        String pickStrategy = withDetails ? router.strategyNameOf(processed, primary) : null;

        // 3. Execute: primary, then the fallback chain of the failure kind
        ProviderResolution served = primary;
        LlmChatResponse response = null;
        LlmException primaryError = null;
        // every target refused by its context window: one error that lists each (LiteLLM ContextWindowExceededError)
        boolean allWindow = true;
        List<String> windowDrops = new java.util.ArrayList<>();
        try {
            LlmException cooled = cooledPrimary(st, primary);
            if (cooled != null) {
                throw cooled;
            }
            response = callWithRetries(st, primary);
        } catch (LlmException ex) {
            primaryError = ex;
            LlmFailureKind kind = ex.failureKind();
            allWindow &= kind == LlmFailureKind.CONTEXT_WINDOW_EXCEEDED;
            windowDrops.add(primary.describe() + ": " + ex.getMessage());
            ProviderResolution from = primary;
            for (ProviderResolution next : failoverTargets(kind, keys, primary, st.attempted, chatUsable(capable(st.processed)), router.effectiveTags(st.processed))) {
                boolean repick = st.repick && next.group() != null && next.group().equals(from.group());
                st.repick = false;
                if (!repick && st.fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                if (repick) {
                    log.warn("LLMate re-pick: {} -> {} after {} (no wait)", from.describe(), next.describe(), kind);
                } else {
                    st.fallbackDepth++;
                    metrics.fallback(from.describe(), next.describe(), from.group(), kind);
                    log.warn("LLMate fallback #{}: {} -> {} after {}", st.fallbackDepth, from.describe(),
                            next.describe(), kind);
                }
                try {
                    response = callWithRetries(st, next);
                    served = next;
                    break;
                } catch (LlmException hopError) {
                    primaryError.addSuppressed(hopError);
                    allWindow &= hopError.failureKind() == LlmFailureKind.CONTEXT_WINDOW_EXCEEDED;
                    windowDrops.add(next.describe() + ": " + hopError.getMessage());
                    from = next;
                }
            }
        }
        if (response == null && allWindow && windowDrops.size() > 1) {
            primaryError = new com.llmate.exception.LlmProviderException(primary.resolvedProvider(),
                    "HTTP 400: no deployment of " + st.group + " fits the prompt: " + String.join("; ", windowDrops),
                    400, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, null, primaryError);
        }

        if (response != null) {
            router.rePin(st.processed, served, response.getUsage());
        }
        logDecision(st, primary, response == null ? null : served, primaryError, response == null ? null : response.getUsage());
        if (response == null) {
            long duration = System.currentTimeMillis() - start;
            LlmChatRequest routed = processed.withProviderAndModel(primary.resolvedProvider(),
                    primary.resolvedModel());
            applyErrorHandlers(routed, primaryError, duration);
            throw primaryError;
        }

        // 4. Post-process through all filters
        long duration = System.currentTimeMillis() - start;
        LlmChatRequest routed = processed.withProviderAndModel(served.resolvedProvider(), served.resolvedModel());
        LlmChatResponse result = applyPostProcessors(routed, response, duration);
        result.setServedBy(served.describe());
        result.setFallbackDepth(st.fallbackDepth);
        result.setRetries(st.retries);
        result.setAttempted(List.copyOf(st.attempted));
        result.setCost(costOf(served, result, processed));
        result.setModelGroup(st.group);
        result.setDurationMs(duration);
        if (withDetails && pickCandidates != null && !pickCandidates.isEmpty()) {
            result.setCandidates(pickCandidates);
            result.setStrategy(pickStrategy);
        }
        metrics.served(served.describe(), served.group(), st.fallbackDepth);
        result.setCacheKey(cacheKey);
        if (cacheKey != null && !cc.noStore()) {
            responseCache.put(cacheKey, result, cc.ttl() != null ? cc.ttl() : props.getCache().getTtl());
        }
        return result;
    }

    /** {@code default-on}: cached unless the request says otherwise; {@code default-off}: only when {@code cache.use=true}. */
    private boolean cacheEnabledFor(com.llmate.cache.CacheControls cc) {
        if ("default-off".equalsIgnoreCase(props.getCache().getMode())) {
            return cc.use() == Boolean.TRUE;
        }
        return cc.use() != Boolean.FALSE;
    }

    /**
     * A plain {@code provider/model} primary that is cooling down is not called when a healthy failover target
     * exists: the call goes straight to the fallback chain (LiteLLM: cooled deployments are never picked).
     * With no healthy target the primary is tried anyway (safety net). Returns the synthetic failure to fail over
     * from, or null to call the primary.
     */
    private LlmException cooledPrimary(CallState st, ProviderResolution primary) {
        return cooledPrimary(st.attempted, st.keys, primary, null, router.effectiveTags(st.processed));
    }

    private LlmException cooledPrimary(Set<String> attempted, List<String> keys, ProviderResolution primary,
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
    private boolean immediateRepick(ProviderResolution target, LlmException failure, boolean freeSibling) {
        if (freeSibling) {
            metrics.retry(target.resolvedProvider(), target.group(), failure.failureKind());
        }
        return freeSibling;
    }

    /** True when the group of {@code target} has another deployment not yet attempted and not cooling down. */
    private boolean hasFreeSibling(ProviderResolution target, CallState st) {
        return hasFreeSibling(target, st.attempted, router.effectiveTags(st.processed), null);
    }

    private boolean hasFreeSibling(ProviderResolution target, Set<String> attempted, Set<String> effectiveTags,
            java.util.function.Predicate<ProviderResolution> usable) {
        if (target.group() == null) {
            return false;
        }
        return router.deployments().siblings(target, effectiveTags).stream()
                .anyMatch(r -> !attempted.contains(r.describe()) && !cooldowns.isCoolingDown(r.describe())
                        && (usable == null || usable.test(r)));
    }

    /** Input / output cost of {@code usage} at the price of the target behind a served-by value; null when unpriced. */
    public CostCalculator.Cost costOfServed(String servedBy, com.llmate.model.LlmUsage usage) {
        if (servedBy == null || usage == null) {
            return null;
        }
        int slash = servedBy.indexOf('/');
        if (slash < 0) {
            return null;
        }
        var r = new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1));
        return adjusted(r.resolvedProvider(), CostCalculator.of(router.deployments().price(r).orElse(null), usage));
    }

    /** Cost of {@code n} generated images at the per-image price of the target behind {@code servedBy}; null when unpriced. */
    public Double imageCostOfServed(String servedBy, int n, String size, String quality) {
        return unitCost(servedBy, n, i -> i.imagePrice(size, quality), 1d);
    }

    public Double imageCostOfServed(String servedBy, int n) {
        return unitCost(servedBy, n, com.llmate.routing.ModelCatalog.Info::imageCost, 1d);
    }

    /** Cost of {@code chars} characters of speech input (per-million-character price); null when unpriced. */
    public Double characterCostOfServed(String servedBy, int chars) {
        return unitCost(servedBy, chars, com.llmate.routing.ModelCatalog.Info::charCost, 1_000_000d);
    }

    /** Cost of {@code seconds} of transcribed audio at the per-second price of the target behind {@code servedBy}; null when unpriced. */
    public Double secondCostOfServed(String servedBy, double seconds) {
        return unitCost(servedBy, 1, i -> i.secondCost() == null ? null : i.secondCost() * seconds, 1d);
    }

    private Double unitCost(String servedBy, long units, java.util.function.Function<com.llmate.routing.ModelCatalog.Info, Double> price,
            double perUnits) {
        int slash = servedBy == null ? -1 : servedBy.indexOf('/');
        if (slash < 0) {
            return null;
        }
        var r = new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1));
        Double p = infoOf(r).map(price).orElse(null);
        return p == null ? null : p * units / perUnits * costFactor(r.resolvedProvider()) + fixedAmount(r.resolvedProvider());
    }

    private double costFactor(String provider) {
        var adj = props.getRouting().getCostAdjustments();
        var a = adj.getOrDefault(provider, adj.get("global"));
        return a == null ? 1d : CostCalculator.factor(a.getDiscount(), a.getMargin());
    }

    /** The configured fixed amount per priced call of the provider (or {@code global}); 0 when none. */
    private double fixedAmount(String provider) {
        var adj = props.getRouting().getCostAdjustments();
        var a = adj.getOrDefault(provider, adj.get("global"));
        return a == null ? 0d : a.getFixedAmount();
    }

    /** Applies the configured discount and margin, then the fixed amount, of the provider (or {@code global}) to a computed cost. */
    private CostCalculator.Cost adjusted(String provider, CostCalculator.Cost c) {
        if (c == null) {
            return null;
        }
        double f = costFactor(provider);
        CostCalculator.Cost scaled = f == 1d ? c : c.scaled(f);
        double fixed = fixedAmount(provider);
        return fixed == 0d ? scaled : scaled.plus(fixed);
    }

    /** Cost of a response from the price of the deployment / model that served it; null when unpriced. */
    private Double costOf(ProviderResolution served, LlmChatResponse r, LlmChatRequest request) {
        String tenant = request.getTenantId();
        var c = adjusted(served.resolvedProvider(), CostCalculator.of(router.deployments().price(served).orElse(null), r.getUsage()));
        if (c == null) {
            return null;
        }
        metrics.cost(served.resolvedProvider(), served.resolvedModel(), c.total(), tenant);
        recordSpend(served, c.total());
        recordRequestSpend(request, c.total());
        return c.total();
    }

    /** Adds the cost of a non-chat call (embedding, image, speech) to the budget windows of the target behind {@code servedBy}. */
    public void recordSpendOfServed(String servedBy, Double cost) {
        int slash = servedBy == null ? -1 : servedBy.indexOf('/');
        if (cost == null || cost <= 0 || slash < 0) {
            return;
        }
        recordSpend(new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1)), cost);
    }

    /** Adds the cost to the tenant and tag windows of the request. */
    private void recordRequestSpend(LlmChatRequest request, double cost) {
        var b = router.deployments().budgets();
        if (!b.isEmpty()) {
            b.recordNames(com.llmate.routing.Budgets.requestNames(request.getTenantId(), router.effectiveTags(request)), cost);
        }
    }

    /** A request whose tenant or tag budget is used up is refused (429) before it is routed. */
    private void checkRequestBudget(LlmChatRequest request) {
        var b = router.deployments().budgets();
        if (b.isEmpty()) {
            return;
        }
        String over = b.firstOver(com.llmate.routing.Budgets.requestNames(request.getTenantId(), router.effectiveTags(request)));
        if (over != null) {
            throw new com.llmate.exception.LlmBudgetExceededException("Budget exceeded for " + over);
        }
    }

    /** Adds the cost of a served call to the budget windows of its provider and deployment. */
    private void recordSpend(ProviderResolution served, double cost) {
        var b = router.deployments().budgets();
        if (b.isEmpty()) {
            return;
        }
        var d = router.deployments().deploymentOf(served);
        b.record(d.map(Deployment::providerType).orElse(served.resolvedProvider()), d.map(Deployment::id).orElse(served.resolvedProvider()), cost);
    }

    /** Hard limits: refuse a saturated deployment before calling it (no retry, no cooldown; the chain moves on). */
    private void checkHardLimit(ProviderResolution target) {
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

    /**
     * {@code llmate.routing.fallback-overrides}: when {@code target} is not the first target tried, its configured
     * temperature / max tokens replace the request's (LiteLLM dict fallback targets).
     */
    private LlmChatRequest applyFallbackOverride(CallState st, ProviderResolution target, LlmChatRequest routed) {
        var overrides = props.getRouting().getFallbackOverrides();
        if (overrides.isEmpty() || st.attempted.isEmpty() || st.attempted.iterator().next().equals(target.describe())) {
            return routed;
        }
        var o = overrides.get(target.describe());
        if (o == null) {
            return routed;
        }
        if (o.getTemperature() != null) {
            routed.setTemperature(o.getTemperature());
        }
        if (o.getMaxTokens() != null) {
            routed.setMaxTokens(o.getMaxTokens());
        }
        return routed;
    }

    private Optional<com.llmate.routing.ModelCatalog.Info> infoOf(ProviderResolution t) {
        return router.deployments().deploymentOf(t).flatMap(router.deployments()::info)
                .or(() -> router.deployments().catalog().find(t.resolvedProvider(), t.resolvedModel()));
    }

    /** With {@code capability-check}: a predicate keeping the targets that can serve {@code r}; null (no filter) otherwise. */
    /** A chat failover target must serve chat ({@code supported-endpoints}) and pass the capability predicate, when set. */
    private java.util.function.Predicate<ProviderResolution> chatUsable(java.util.function.Predicate<ProviderResolution> capable) {
        return r -> router.deployments().serves(r.resolvedProvider(), LlmCapability.CHAT) && (capable == null || capable.test(r));
    }

    private java.util.function.Predicate<ProviderResolution> capable(LlmChatRequest r) {
        if (!props.getRouting().isCapabilityCheck()) {
            return null;
        }
        return t -> dropsParams(t) || com.llmate.routing.CapabilityCheck.missing(r, infoOf(t).orElse(null)).isEmpty();
    }

    /**
     * Candidates the request cannot use are marked: {@code capability: vision, tools...} (capability check on, no
     * drop-params) and {@code context-window} (prompt above the window). Only the eligible ones are re-labelled.
     */
    private List<java.util.Map<String, String>> annotated(LlmChatRequest request, List<java.util.Map<String, String>> in) {
        if (in.isEmpty()) {
            return in;
        }
        List<java.util.Map<String, String>> out = new ArrayList<>();
        for (var c : in) {
            String key = c.get("key");
            int slash = key == null ? -1 : key.indexOf('/');
            if (slash < 0 || !"eligible".equals(c.get("status"))) {
                out.add(c);
                continue;
            }
            var t = new ProviderResolution(null, key.substring(0, slash), key.substring(slash + 1));
            String status = c.get("status");
            if (props.getRouting().isCapabilityCheck() && !dropsParams(t)) {
                var missing = com.llmate.routing.CapabilityCheck.missing(request, infoOf(t).orElse(null));
                if (!missing.isEmpty()) {
                    status = "capability: " + String.join(", ", missing);
                }
            }
            if ("eligible".equals(status)) {
                try {
                    contextWindow.check(request, t.resolvedProvider(), t.resolvedModel(),
                            router.deployments().maxInputTokensOf(t));
                } catch (LlmException e) {
                    status = "context-window";
                }
            }
            out.add(Map.of("key", key, "status", status));
        }
        return out;
    }

    /** {@code drop-params}: the deployment's own setting, else the router default. */
    private boolean dropsParams(ProviderResolution t) {
        Boolean own = router.deployments().deploymentOf(t).map(d -> router.deployments().dropParamsOf(d.id())).orElse(null);
        return own != null ? own : props.getRouting().isDropParams();
    }

    /** An incapable primary is swapped for the first capable, usable sibling; none: kept (the call then fails with a 400). */
    private ProviderResolution capablePrimary(LlmChatRequest r, ProviderResolution primary) {
        var ok = capable(r);
        if (ok == null || primary.group() == null || ok.test(primary)) {
            return primary;
        }
        return router.deployments().siblings(primary, router.effectiveTags(r)).stream()
                .filter(ok).filter(x -> !cooldowns.isCoolingDown(x.describe())).findFirst().orElse(primary);
    }

    /** {@code routing.capability-check}: refuse a target that lacks a capability the request needs. */
    /** Client headers go upstream only for the model groups listed in {@code routing.forward-client-headers}. */
    private LlmChatRequest forwardClientHeaders(LlmChatRequest routed, ProviderResolution target) {
        return ClientHeaders.applyTo(routed, target, props.getRouting().getForwardClientHeaders());
    }

    /** Forwards the session id upstream as the deployment's {@code provider-affinity-header}, through {@code http_headers}. */
    private LlmChatRequest affinityHeader(LlmChatRequest routed, ProviderResolution target) {
        String name = router.deployments().affinityHeaderOf(target.resolvedProvider());
        String session = name == null ? null : LlmRouter.sessionId(routed);
        if (session == null) {
            return routed;
        }
        Map<String, Object> o = new java.util.HashMap<>(routed.getProviderOptions());
        Map<String, String> h = new java.util.HashMap<>();
        if (o.get("http_headers") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));
        }
        h.put(name, session);
        o.put("http_headers", h);
        routed.setProviderOptions(o);
        return routed;
    }

    private LlmChatRequest capabilityCheck(LlmChatRequest routed, ProviderResolution target) {
        if (!props.getRouting().isCapabilityCheck()) {
            return routed;
        }
        if (dropsParams(target)) {
            var missing = com.llmate.routing.CapabilityCheck.missing(routed, infoOf(target).orElse(null));
            if (!missing.isEmpty()) {
                log.debug("drop-params on {}: dropping {}", target.describe(), missing);
                return com.llmate.routing.CapabilityCheck.drop(routed, missing);
            }
            return routed;
        }
        com.llmate.routing.CapabilityCheck.check(routed, target.resolvedProvider(), target.resolvedModel(),
                infoOf(target));
        return routed;
    }

    /** One target: attempt, and retry according to the policy. Throws the final typed failure. */
    private LlmChatResponse callWithRetries(CallState st, ProviderResolution target) {
        st.attempted.add(target.describe());
        LlmChatRequest routed = applyFallbackOverride(st, target, st.processed.withProviderAndModel(
                target.resolvedProvider(), target.resolvedModel()));
        contextWindow.check(routed, target.resolvedProvider(), target.resolvedModel(),
                router.deployments().maxInputTokensOf(target));
        routed = affinityHeader(forwardClientHeaders(capabilityCheck(routed, target), target), target);
        checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            int attemptNo = st.attempts.getAndIncrement();
            metrics.attempt(target.describe());
            try {
                if (props.getTesting().isMocksEnabled()) {
                    Optional<LlmException> mock = MockFailures.forAttempt(routed, target.resolvedProvider(),
                            attemptNo);
                    if (mock.isPresent()) {
                        throw mock.get();
                    }
                }
                LlmChatResponse ok = chatWithTimeout(target, routed);
                cooldowns.onSuccess(target.describe());
                return ok;
            } catch (RuntimeException ex) {
                if (isCallerError(ex)) {
                    throw ex;
                }
                LlmException failure = classify(target.resolvedProvider(), ex);
                metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
                cooldowns.onFailure(target.describe(), failure);
                int budget = retryBudget(st.retriesOverride, target, st.group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, retryContext(st))) {
                    if (immediateRepick(target, failure, hasFreeSibling(target, st))) {
                        st.retries++;
                        st.repick = true;
                        throw failure;
                    }
                    Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                    log.warn("LLMate retry {}/{} on {} in {} ms after {}", retriesDone + 1, budget,
                            target.describe(), wait.toMillis(), failure.failureKind());
                    metrics.retry(target.resolvedProvider(), target.group(), failure.failureKind());
                    metrics.retryWait(target.resolvedProvider(), target.group(), failure.failureKind(), wait);
                    try {
                        sleeper.sleep(wait);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw failure;
                    }
                    retriesDone++;
                    st.retries++;
                    continue;
                }
                throw failure;
            }
        }
    }

    // -- Streaming Chat -------------------------------------------

    /**
     * Reactive streaming chat -- returns a cold Flux of token chunks.
     */
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        return chatStreamWithFallback(request);
    }

    /**
     * Streaming with typed retries and fallback. A failure before the first content chunk is retried
     * on the same target (policy permitting) and then moved to the next unattempted fallback target.
     * After content was sent the stream only continues on the next target when
     * {@code llmate.routing.mid-stream-fallback=true}; the partial text is then passed on as an
     * assistant prefix.
     */
    public Flux<LlmStreamChunk> chatStreamWithFallback(LlmChatRequest request) {
        return chatStreamPlan(request).flux();
    }

    /** A stream and the first target it will try (known before the first byte, so a controller can put it in a header). */
    public record StreamPlan(String primary, Flux<LlmStreamChunk> flux) {
    }

    /** As {@link #chatStreamWithFallback}, also telling the primary target the stream starts on. */
    public StreamPlan chatStreamPlan(LlmChatRequest request) {
        LlmChatRequest processed = router.preRoute(applyPreProcessors(request));
        // response cache (opt-in: call type "stream"): a hit is replayed as chunks, a completed text stream is stored
        com.llmate.cache.CacheControls cc = com.llmate.cache.CacheControls.of(processed);
        String cacheKey = null;
        if (responseCache != null && props.getCache().supports("stream") && cacheEnabledFor(cc)) {
            cacheKey = com.llmate.cache.CacheKeys.chatKey(processed,
                    cc.namespace() != null ? cc.namespace() : props.getCache().getNamespace());
            if (!cc.noCache()) {
                Optional<LlmChatResponse> hit = responseCache.get(cacheKey, cc.sMaxAge());
                if (hit.isPresent()) {
                    metrics.cache(true, processed.getModel());
                    return new StreamPlan("cache", Flux.fromIterable(replayChunks(hit.get())));
                }
                metrics.cache(false, processed.getModel());
            }
        }
        checkRequestBudget(processed);
        router.admit(processed);
        ProviderResolution primary = capablePrimary(processed, router.resolve(processed));
        CallState st = new CallState(processed, router.lookupKeys(processed, primary),
                processed.getModel() != null ? processed.getModel() : primary.describe());
        if (includeRouting(processed) || log.isDebugEnabled() || metrics.hasListeners()) {
            st.candidates = annotated(processed, router.candidatesOf(processed, primary));
        }
        StreamRun run = new StreamRun(st);
        long started = System.currentTimeMillis();
        LlmException cooled = cooledPrimary(st, primary);
        Flux<LlmStreamChunk> flux = cooled != null ? run.skipCooled(primary, cooled) : run.attempt(primary, 0);
        if (cacheKey != null && !cc.noStore()) {
            flux = recordForCache(flux, run, cacheKey, cc);
        }
        if (includeRouting(processed)) {
            // on failure the summary still goes out, then the error (the stream ends as it did without the summary)
            flux = flux.onErrorResume(e -> Flux.concat(Flux.just(routingChunk(st, run, started)), Flux.error(e)))
                    .concatWith(Flux.defer(() -> Flux.just(routingChunk(st, run, started))));
        }
        boolean summary = includeRouting(processed);
        return new StreamPlan(primary.describe(), flux
                .doOnComplete(() -> {
                    if (!summary) {
                        settleStreamCost(st, run); // with the summary, the routing chunk settles it
                    }
                    logStreamDecision(st, primary, run.lastTarget, null, run.usage);
                })
                .doOnError(e -> logStreamDecision(st, primary, null,
                        e instanceof LlmException le ? le : null, null)));
    }

    /** Passes the chunks through and, when the stream completes as plain text, stores it as a chat response. */
    private Flux<LlmStreamChunk> recordForCache(Flux<LlmStreamChunk> flux, StreamRun run, String key,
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
                responseCache.put(key, r, cc.ttl() != null ? cc.ttl() : props.getCache().getTtl());
            });
        });
    }

    /** A cached response as stream chunks: the text in one chunk, then the final one with the usage. */
    private static List<LlmStreamChunk> replayChunks(LlmChatResponse r) {
        Map<String, Object> hit = Map.of("cacheHit", true);
        return List.of(
                new LlmStreamChunk(r.getId(), r.getProvider(), r.getModel(), r.firstContent(), false, null, hit),
                new LlmStreamChunk(r.getId(), r.getProvider(), r.getModel(), "", true, r.getUsage(), hit));
    }

    /** DEBUG decision line for a streaming call (same format as the blocking one). */
    private void logStreamDecision(CallState st, ProviderResolution primary, ProviderResolution served,
                                   LlmException error, com.llmate.model.LlmUsage usage) {
        if (error == null) {
            router.rePin(st.processed, served, usage);
        }
        logDecision(st, primary, served, error, usage);
    }

    /** {@code providerOptions.include_routing=true}: end the stream with a routing summary event. */
    boolean includeRouting(LlmChatRequest r) {
        Object v = r == null || r.getProviderOptions() == null ? null : r.getProviderOptions().get("include_routing");
        if (v == null) {
            return props.getRouting().isExposeDecision();
        }
        return Boolean.TRUE.equals(v) || (v instanceof String s && Boolean.parseBoolean(s.trim()));
    }

    /**
     * Last event of a stream (opt-in): the routing outcome that blocking calls send as headers, which a stream cannot
     * because its headers go out before the serving target is known. Empty delta, under {@code providerOptions.routing}.
     */
    private LlmStreamChunk routingChunk(CallState st, StreamRun run, long started) {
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
        }
        return LlmStreamChunk.builder().deltaContent("").provider(served == null ? null : served.resolvedProvider())
                .model(served == null ? null : served.resolvedModel())
                .providerOptions(Map.of("routing", routing)).build();
    }

    /**
     * Cost of a finished stream, recorded once against the target that served it (cost metrics, deployment, tenant and
     * tag budgets). Called on completion, whether or not the routing summary goes out.
     */
    private CostCalculator.Cost settleStreamCost(CallState st, StreamRun run) {
        ProviderResolution served = run.lastTarget;
        if (served == null || run.usage == null) {
            return null;
        }
        var c = adjusted(served.resolvedProvider(), CostCalculator.of(router.deployments().price(served).orElse(null), run.usage));
        if (c != null) {
            metrics.cost(served.resolvedProvider(), served.resolvedModel(), c.total(), st.processed.getTenantId());
            recordSpend(served, c.total());
            recordRequestSpend(st.processed, c.total());
        }
        return c;
    }

    /** State and recursion of one streaming request. */
    private final class StreamRun {
        private final CallState st;
        private final StringBuilder emitted = new StringBuilder();
        private volatile boolean contentSent;
        private LlmException firstError;
        /** Target of the latest attempt: the one that served the stream when it completes. */
        volatile ProviderResolution lastTarget;
        /** Usage reported by the final chunk of the serving target (null when the provider reports none). */
        volatile com.llmate.model.LlmUsage usage;

        StreamRun(CallState st) {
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
                LlmChatRequest candidate = applyFallbackOverride(st, target, base.withProviderAndModel(
                        target.resolvedProvider(), target.resolvedModel()));
                contextWindow.check(candidate, target.resolvedProvider(), target.resolvedModel(),
                        router.deployments().maxInputTokensOf(target));
                LlmChatRequest routed = affinityHeader(forwardClientHeaders(capabilityCheck(candidate, target), target), target);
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
                            var adm = admitAttempt(target, routed);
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
            if (isCallerError(ex)) {
                return Flux.error(ex);
            }
            LlmException failure = classify(target.resolvedProvider(), ex);
            metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
            cooldowns.onFailure(target.describe(), failure);
            log.warn("Stream failure on {} ({}): {}", target.describe(), failure.failureKind(),
                    failure.getMessage());

            boolean repick = false;
            if (!contentSent) {
                int budget = retryBudget(st.retriesOverride, target, st.group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, retryContext(st))) {
                    if (immediateRepick(target, failure, hasFreeSibling(target, st))) {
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
            java.util.function.Predicate<ProviderResolution> usable = chatUsable(capable(st.processed));
            if (contentSent) {
                java.util.function.Predicate<ProviderResolution> base = usable;
                usable = t -> router.deployments().canTakeAssistantPrefill(t.resolvedProvider()) && (base == null || base.test(t));
            }
            for (ProviderResolution nx : failoverTargets(firstError.failureKind(), st.keys, target,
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

    // -- Non-chat endpoints (same call loop: resolve, retry, fallback) --------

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
        Duration limit = secondsToDuration(timeout);
        Integer override = numRetries == null ? null : Math.max(0, numRetries);
        router.admitOp(provider, model, timeout, tags);
        ProviderResolution primary = resolveOp(provider, model, cap, router.effectiveTags(tags));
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
            LlmException cooled = cooledPrimary(attempted, keys, primary, usable, effTags);
            if (cooled != null) {
                throw cooled;
            }
            R v = opWithRetries(group, keys, attempted, primary, invoke, retries, override, limit, effTags, usable, repick);
            logOpDecision(cap, group, keys, primary, attempted, primary.describe(), 0, retries[0], null);
            return new OpResult<>(v, primary.describe(), 0, retries[0], List.copyOf(attempted), group,
                    System.currentTimeMillis() - opStart);
        } catch (LlmException first) {
            ProviderResolution from = primary;
            for (ProviderResolution next : failoverTargets(first.failureKind(), keys, primary,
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
                    logOpDecision(cap, group, keys, primary, attempted, next.describe(), fallbackDepth, retries[0], null);
                    return new OpResult<>(r, next.describe(), fallbackDepth, retries[0], List.copyOf(attempted), group,
                            System.currentTimeMillis() - opStart);
                } catch (LlmException hop) {
                    first.addSuppressed(hop);
                    from = next;
                }
            }
            logOpDecision(cap, group, keys, primary, attempted, null, fallbackDepth, retries[0], first);
            throw first;
        }
    }

    private <R> R opWithRetries(String group, List<String> keys, Set<String> attempted, ProviderResolution target,
            java.util.function.Function<ProviderResolution, R> invoke, int[] totalRetries, Integer override,
            Duration limit, Set<String> effTags, java.util.function.Predicate<ProviderResolution> usable,
            boolean[] repick) {
        attempted.add(target.describe());
        checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            metrics.attempt(target.describe());
            try {
                Duration callLimit = limit != null ? limit : defaultTimeout(target);
                R r = measured(target, () -> withTimeout(target.resolvedProvider(), callLimit, () -> invoke.apply(target)));
                cooldowns.onSuccess(target.describe());
                if (retriesDone == 0 && attempted.size() == 1) {
                    metrics.served(target.describe(), target.group(), 0);
                }
                return r;
            } catch (RuntimeException ex) {
                if (isCallerError(ex)) {
                    throw ex;
                }
                LlmException failure = classify(target.resolvedProvider(), ex);
                metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
                cooldowns.onFailure(target.describe(), failure);
                RetryPolicy.Context ctx = RetryPolicy.Context.single(
                        fallbackChains.hasContextWindowChain(keys),
                        fallbackChains.hasContentPolicyChain(keys),
                        fallbackChains.hasRegularChain(keys));
                int budget = retryBudget(override, target, group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, ctx)) {
                    if (immediateRepick(target, failure, hasFreeSibling(target, attempted, effTags, usable))) {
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

    private static String modelOr(ProviderResolution r, String requested) {
        return r.resolvedModel() != null ? r.resolvedModel() : requested;
    }

    /** Generate vector embeddings for the given inputs. */
    public OpResult<LlmEmbeddingResponse> embedWithMeta(LlmEmbeddingRequest request) {
        return embedWithMeta(request, null);
    }

    /** As above with a per-request retry budget ({@code num_retries}), null for the configured policy. */
    public OpResult<LlmEmbeddingResponse> embedWithMeta(LlmEmbeddingRequest request, Integer numRetries) {
        return embedWithMeta(request, numRetries, null);
    }

    /** As above with a per-request timeout in seconds (null = adapter's own timeouts). */
    public OpResult<LlmEmbeddingResponse> embedWithMeta(LlmEmbeddingRequest request, Integer numRetries, Double timeout) {
        return embedWithMeta(request, numRetries, timeout, Set.of());
    }

    /** As above with routing tags (see {@code providerOptions.tags} on chat). */
    public OpResult<LlmEmbeddingResponse> embedWithMeta(LlmEmbeddingRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        if (embeddingCache == null || !props.getCache().supports("embeddings") || "default-off".equalsIgnoreCase(props.getCache().getMode())
                || request.getInputs() == null || request.getInputs().isEmpty()) {
            return embedUncached(request, numRetries, timeout, tags);
        }
        // per-element cache: upstream is called only for the inputs not cached, results are merged in order
        List<String> inputs = request.getInputs();
        List<String> keys = new ArrayList<>();
        List<float[]> out = new ArrayList<>();
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            String k = com.llmate.cache.CacheKeys.embeddingKey(request.getProvider(), request.getModel(),
                    inputs.get(i), props.getCache().getNamespace());
            keys.add(k);
            Optional<float[]> hit = embeddingCache.get(k, null);
            out.add(hit.orElse(null));
            if (hit.isEmpty()) {
                missing.add(i);
            }
            metrics.cache(hit.isPresent(), request.getModel());
        }
        if (missing.isEmpty()) {
            return new OpResult<>(new LlmEmbeddingResponse(request.getProvider(), request.getModel(), out,
                    LlmUsage.empty()), "cache", 0, 0, List.of());
        }
        LlmEmbeddingRequest sub = new LlmEmbeddingRequest(request.getProvider(), request.getModel(),
                missing.stream().map(inputs::get).toList(), request.getTenantId());
        OpResult<LlmEmbeddingResponse> r = embedUncached(sub, numRetries, timeout, tags);
        List<float[]> got = r.value().getEmbeddings();
        for (int j = 0; j < missing.size() && j < got.size(); j++) {
            out.set(missing.get(j), got.get(j));
            embeddingCache.put(keys.get(missing.get(j)), got.get(j), props.getCache().getTtl());
        }
        LlmEmbeddingResponse merged = new LlmEmbeddingResponse(r.value().getProvider(), r.value().getModel(), out,
                r.value().getUsage());
        return new OpResult<>(merged, r.servedBy(), r.fallbackDepth(), r.retries(), r.attempted(), r.group(), r.durationMs());
    }

    private OpResult<LlmEmbeddingResponse> embedUncached(LlmEmbeddingRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        int inputs = request.getInputs() == null ? 0 : request.getInputs().size();
        if (props.getRouting().isSplitOversizedBatches() && request.getModel() != null && inputs > 1) {
            java.util.OptionalInt chunk = router.deployments().batchChunkOf(request.getModel());
            if (chunk.isPresent() && inputs > chunk.getAsInt()) {
                return embedInChunks(request, chunk.getAsInt(), numRetries, timeout, tags);
            }
        }
        return router.deployments().withBatchSize(inputs, () -> callOpMeta(LlmCapability.EMBEDDINGS, request.getProvider(),
                request.getModel(), numRetries, timeout, tags, r -> {
            if (request.getModel() == null || request.getModel().isBlank()) {
                // legacy behaviour: a provider alone resolves to that provider's default model
                r = router.resolve(request.getProvider(), null);
            }
            return r.adapter().embed(new LlmEmbeddingRequest(r.resolvedProvider(), r.resolvedModel(),
                    request.getInputs(), request.getTenantId()));
        }));
    }

    /** An oversized batch as consecutive chunks of {@code size}, each sent to a deployment that takes it; vectors kept in order. */
    private OpResult<LlmEmbeddingResponse> embedInChunks(LlmEmbeddingRequest request, int size, Integer numRetries,
            Double timeout, Set<String> tags) {
        List<float[]> vectors = new java.util.ArrayList<>();
        long prompt = 0;
        long completion = 0;
        int retries = 0;
        int depth = 0;
        long took = 0;
        List<String> attempted = new java.util.ArrayList<>();
        OpResult<LlmEmbeddingResponse> last = null;
        List<String> all = request.getInputs();
        for (int from = 0; from < all.size(); from += size) {
            List<String> part = all.subList(from, Math.min(all.size(), from + size));
            last = embedUncached(new LlmEmbeddingRequest(request.getProvider(), request.getModel(),
                    new java.util.ArrayList<>(part), request.getTenantId()), numRetries, timeout, tags);
            vectors.addAll(last.value().getEmbeddings());
            if (last.value().getUsage() != null) {
                prompt += last.value().getUsage().getPromptTokens();
                completion += last.value().getUsage().getCompletionTokens();
            }
            retries += last.retries();
            depth = Math.max(depth, last.fallbackDepth());
            took += last.durationMs();
            attempted.addAll(last.attempted());
        }
        LlmEmbeddingResponse merged = new LlmEmbeddingResponse(last.value().getProvider(), last.value().getModel(),
                vectors, LlmUsage.of((int) prompt, (int) completion));
        return new OpResult<>(merged, last.servedBy(), depth, retries, attempted, last.group(), took);
    }

    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        return embedWithMeta(request).value();
    }

    /** Generate images from a text prompt. */
    public OpResult<LlmImageResponse> generateImageWithMeta(LlmImageRequest request) {
        return generateImageWithMeta(request, null);
    }

    /** As above with a per-request retry budget ({@code num_retries}), null for the configured policy. */
    public OpResult<LlmImageResponse> generateImageWithMeta(LlmImageRequest request, Integer numRetries) {
        return generateImageWithMeta(request, numRetries, null);
    }

    /** As above with a per-request timeout in seconds (null = adapter's own timeouts). */
    public OpResult<LlmImageResponse> generateImageWithMeta(LlmImageRequest request, Integer numRetries, Double timeout) {
        return generateImageWithMeta(request, numRetries, timeout, Set.of());
    }

    /** As above with routing tags (see {@code providerOptions.tags} on chat). */
    public OpResult<LlmImageResponse> generateImageWithMeta(LlmImageRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        if (imageCache == null || !props.getCache().supports("images")
                || "default-off".equalsIgnoreCase(props.getCache().getMode()) || request.getPrompt() == null) {
            return generateImageUncached(request, numRetries, timeout, tags);
        }
        String key = com.llmate.cache.CacheKeys.mediaKey("img", request.getProvider(), request.getModel(),
                props.getCache().getNamespace(), request.getPrompt(), request.getN(), request.getSize(),
                request.getQuality(), request.getStyle(), request.getOptions());
        Optional<LlmImageResponse> hit = imageCache.get(key, null);
        metrics.cache(hit.isPresent(), request.getModel());
        if (hit.isPresent()) {
            return new OpResult<>(hit.get(), "cache", 0, 0, List.of()).withCacheKey(key);
        }
        OpResult<LlmImageResponse> r = generateImageUncached(request, numRetries, timeout, tags);
        imageCache.put(key, r.value(), props.getCache().getTtl());
        return r.withCacheKey(key);
    }

    private OpResult<LlmImageResponse> generateImageUncached(LlmImageRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        return callOpMeta(LlmCapability.IMAGE_GENERATION, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmImageRequest routed = new LlmImageRequest(r.resolvedProvider(), request.getPrompt(),
                    modelOr(r, request.getModel()), request.getN(), request.getSize(), request.getQuality(),
                    request.getStyle(), request.getOptions());
            return r.adapter().generateImage(routed);
        });
    }

    public LlmImageResponse generateImage(LlmImageRequest request) {
        return generateImageWithMeta(request).value();
    }

    /** Transcribe audio to text. */
    public OpResult<LlmTranscriptionResponse> transcribeWithMeta(LlmTranscriptionRequest request) {
        return transcribeWithMeta(request, null);
    }

    /** As above with a per-request retry budget ({@code num_retries}), null for the configured policy. */
    public OpResult<LlmTranscriptionResponse> transcribeWithMeta(LlmTranscriptionRequest request, Integer numRetries) {
        return transcribeWithMeta(request, numRetries, null);
    }

    /** As above with a per-request timeout in seconds (null = adapter's own timeouts). */
    public OpResult<LlmTranscriptionResponse> transcribeWithMeta(LlmTranscriptionRequest request, Integer numRetries, Double timeout) {
        return transcribeWithMeta(request, numRetries, timeout, Set.of());
    }

    public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        return transcribeWithMeta(request).value();
    }

    /** Convert text to speech audio. */
    public OpResult<LlmTtsResponse> textToSpeechWithMeta(LlmTtsRequest request) {
        return textToSpeechWithMeta(request, null);
    }

    /** As above with a per-request retry budget ({@code num_retries}), null for the configured policy. */
    public OpResult<LlmTtsResponse> textToSpeechWithMeta(LlmTtsRequest request, Integer numRetries) {
        return textToSpeechWithMeta(request, numRetries, null);
    }

    /** As above with a per-request timeout in seconds (null = adapter's own timeouts). */
    public OpResult<LlmTtsResponse> textToSpeechWithMeta(LlmTtsRequest request, Integer numRetries, Double timeout) {
        return textToSpeechWithMeta(request, numRetries, timeout, Set.of());
    }

    /** As above with routing tags (see {@code providerOptions.tags} on chat). */
    public OpResult<LlmTtsResponse> textToSpeechWithMeta(LlmTtsRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        if (ttsCache == null || !props.getCache().supports("speech")
                || "default-off".equalsIgnoreCase(props.getCache().getMode()) || request.getInput() == null) {
            return textToSpeechUncached(request, numRetries, timeout, tags);
        }
        String key = com.llmate.cache.CacheKeys.mediaKey("tts", request.getProvider(), request.getModel(),
                props.getCache().getNamespace(), request.getInput(), request.getVoice(), request.getSpeed(),
                request.getResponseFormat());
        Optional<LlmTtsResponse> hit = ttsCache.get(key, null);
        metrics.cache(hit.isPresent(), request.getModel());
        if (hit.isPresent()) {
            return new OpResult<>(hit.get(), "cache", 0, 0, List.of()).withCacheKey(key);
        }
        OpResult<LlmTtsResponse> r = textToSpeechUncached(request, numRetries, timeout, tags);
        ttsCache.put(key, r.value(), props.getCache().getTtl());
        return r.withCacheKey(key);
    }

    private OpResult<LlmTtsResponse> textToSpeechUncached(LlmTtsRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        return callOpMeta(LlmCapability.AUDIO_TTS, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmTtsRequest routed = new LlmTtsRequest(r.resolvedProvider(), modelOr(r, request.getModel()),
                    request.getInput(), request.getVoice(), request.getSpeed(), request.getResponseFormat());
            return r.adapter().textToSpeech(routed);
        });
    }

    /** As above with routing tags: the non-chat call loop (retries, fallbacks, cooldowns, queue). Not cached. */
    public OpResult<LlmTranscriptionResponse> transcribeWithMeta(LlmTranscriptionRequest request, Integer numRetries,
            Double timeout, Set<String> tags) {
        return callOpMeta(LlmCapability.AUDIO_TRANSCRIPTION, request.getProvider(), request.getModel(), numRetries, timeout,
                tags, r -> {
                    LlmTranscriptionRequest routed = new LlmTranscriptionRequest(r.resolvedProvider(),
                            modelOr(r, request.getModel()), request.getAudioResource(), request.getLanguage(),
                            request.getPrompt(), request.getResponseFormat(), request.getTemperature());
                    return r.adapter().transcribe(routed);
                });
    }

    /**
     * Cost of a transcription (LiteLLM {@code cost/transcription}): per second of audio when the response gives its
     * duration; null when the duration or the price is unknown (the audio is not decoded to measure it).
     */
    public Double transcriptionCostOfServed(String servedBy, LlmTranscriptionResponse response) {
        if (response == null || response.getDuration() == null || response.getDuration() <= 0) {
            return null;
        }
        return secondCostOfServed(servedBy, response.getDuration());
    }

    public LlmTtsResponse textToSpeech(LlmTtsRequest request) {
        return textToSpeechWithMeta(request).value();
    }

    /** Moderate content for safety violations. */
    public OpResult<LlmModerationResponse> moderateWithMeta(LlmModerationRequest request) {
        return moderateWithMeta(request, null);
    }

    /** As above with a per-request retry budget ({@code num_retries}), null for the configured policy. */
    public OpResult<LlmModerationResponse> moderateWithMeta(LlmModerationRequest request, Integer numRetries) {
        return moderateWithMeta(request, numRetries, null);
    }

    /** As above with a per-request timeout in seconds (null = adapter's own timeouts). */
    public OpResult<LlmModerationResponse> moderateWithMeta(LlmModerationRequest request, Integer numRetries, Double timeout) {
        return moderateWithMeta(request, numRetries, timeout, Set.of());
    }

    /** As above with routing tags (see {@code providerOptions.tags} on chat). */
    public OpResult<LlmModerationResponse> moderateWithMeta(LlmModerationRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        if (moderationCache == null || !props.getCache().supports("moderation")
                || "default-off".equalsIgnoreCase(props.getCache().getMode()) || request.getInput() == null) {
            return moderateUncached(request, numRetries, timeout, tags);
        }
        String key = com.llmate.cache.CacheKeys.moderationKey(request.getProvider(), request.getModel(),
                request.getInput(), props.getCache().getNamespace());
        Optional<LlmModerationResponse> hit = moderationCache.get(key, null);
        metrics.cache(hit.isPresent(), request.getModel());
        if (hit.isPresent()) {
            return new OpResult<>(hit.get(), "cache", 0, 0, List.of()).withCacheKey(key);
        }
        OpResult<LlmModerationResponse> r = moderateUncached(request, numRetries, timeout, tags);
        moderationCache.put(key, r.value(), props.getCache().getTtl());
        return r.withCacheKey(key);
    }

    private OpResult<LlmModerationResponse> moderateUncached(LlmModerationRequest request, Integer numRetries, Double timeout, Set<String> tags) {
        return callOpMeta(LlmCapability.MODERATION, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmModerationRequest routed = new LlmModerationRequest(r.resolvedProvider(),
                    modelOr(r, request.getModel()), request.getInput());
            return r.adapter().moderate(routed);
        });
    }

    public LlmModerationResponse moderate(LlmModerationRequest request) {
        return moderateWithMeta(request).value();
    }

    // -- Async Convenience ----------------------------------------

    /**
     * Async wrapper around {@link #chat(LlmChatRequest)}.
     */
    public CompletableFuture<LlmChatResponse> chatAsync(LlmChatRequest request) {
        return CompletableFuture.supplyAsync(() -> chat(request));
    }

    // -- Memory Access -------------------------------------------

    /**
     * Access the chat memory service for session management.
     */
    public LlmChatMemoryService memory() {
        return memory;
    }

    // -- Private Helpers ------------------------------------------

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

    private LlmChatRequest applyPreProcessors(LlmChatRequest request) {
        LlmChatRequest current = request;
        for (LlmRequestFilter filter : filters) {
            current = filter.preProcess(current);
        }
        return current;
    }

    private LlmChatResponse applyPostProcessors(LlmChatRequest request,
            LlmChatResponse response,
            long durationMs) {
        LlmChatResponse current = response;
        for (LlmRequestFilter filter : filters) {
            current = filter.postProcess(request, current, durationMs);
        }
        return current;
    }

    private void applyErrorHandlers(LlmChatRequest request, Exception ex, long durationMs) {
        for (LlmRequestFilter filter : filters) {
            try {
                filter.onError(request, ex, durationMs);
            } catch (Exception filterEx) {
                log.warn("Filter onError threw: {}", filterEx.getMessage());
            }
        }
    }
}
