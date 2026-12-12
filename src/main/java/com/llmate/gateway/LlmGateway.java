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
import com.llmate.gateway.NonChatCallLoop.OpResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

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
    /** The dynamic queue on 429 / 529 (null when off). */
    private final DynamicQueueAdmission dynamicQueue;
    private final DoubleSupplier random;
    private final ContextWindowCheck contextWindow;
    private final Cooldowns cooldowns;
    private final CostService costs;
    private final CallLoopSupport support;
    private final NonChatCallLoop nonChat;
    private final StreamCallLoop streams;
    private final TargetPreparation targets;
    private volatile com.llmate.cache.ResponseCache<LlmChatResponse> responseCache;
    /** Semantic cache behind the exact-match one ({@code llmate.cache.semantic.*}); null when off. */
    private volatile com.llmate.cache.SemanticCache semanticCache;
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
                if (dynamicQueue != null) {
                    dynamicQueue.gate().useSharedStore(store);
                }
            }
            if (sc.isUseUsage()) {
                router.useAdaptiveStore(store);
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

    /** {@code llmate.cache.type=disk}: every response cache keeps one file per entry under {@code dir/<kind>/}. */
    private void useDiskCaches(java.nio.file.Path dir) {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        int max = props.getCache().getMaxEntryChars();
        int n = props.getCache().getMaxEntries();
        this.responseCache = new com.llmate.cache.DiskResponseCache<>(dir.resolve("chat"), mapper, LlmChatResponse.class, n, max, System::currentTimeMillis);
        this.embeddingCache = new com.llmate.cache.DiskResponseCache<>(dir.resolve("emb"), mapper, float[].class, n * 10, max, System::currentTimeMillis);
        this.moderationCache = new com.llmate.cache.DiskResponseCache<>(dir.resolve("mod"), mapper, LlmModerationResponse.class, n, max, System::currentTimeMillis);
        this.imageCache = new com.llmate.cache.DiskResponseCache<>(dir.resolve("img"), mapper, LlmImageResponse.class, n, max, System::currentTimeMillis);
        this.ttsCache = new com.llmate.cache.DiskResponseCache<>(dir.resolve("tts"), mapper, LlmTtsResponse.class, n, max, System::currentTimeMillis);
    }

    /** {@code llmate.cache.type=s3}: every response cache writes objects under {@code prefix + <kind>/}. */
    private void useS3Caches() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        var s = props.getCache().getS3();
        if (s.getBucket() == null || s.getBucket().isBlank()) {
            throw new IllegalStateException("llmate.cache.s3.bucket is required when llmate.cache.type=s3");
        }
        int max = props.getCache().getMaxEntryChars();
        java.util.function.Function<String, String> p = kind -> (s.getPrefix() == null ? "" : s.getPrefix()) + kind + "/";
        this.responseCache = new com.llmate.cache.S3ResponseCache<>(s.getEndpoint(), s.getBucket(), p.apply("chat"), s.getRegion(), s.getAccessKey(), s.getSecretKey(), mapper, LlmChatResponse.class, max, System::currentTimeMillis);
        this.embeddingCache = new com.llmate.cache.S3ResponseCache<>(s.getEndpoint(), s.getBucket(), p.apply("emb"), s.getRegion(), s.getAccessKey(), s.getSecretKey(), mapper, float[].class, max, System::currentTimeMillis);
        this.moderationCache = new com.llmate.cache.S3ResponseCache<>(s.getEndpoint(), s.getBucket(), p.apply("mod"), s.getRegion(), s.getAccessKey(), s.getSecretKey(), mapper, LlmModerationResponse.class, max, System::currentTimeMillis);
        this.imageCache = new com.llmate.cache.S3ResponseCache<>(s.getEndpoint(), s.getBucket(), p.apply("img"), s.getRegion(), s.getAccessKey(), s.getSecretKey(), mapper, LlmImageResponse.class, max, System::currentTimeMillis);
        this.ttsCache = new com.llmate.cache.S3ResponseCache<>(s.getEndpoint(), s.getBucket(), p.apply("tts"), s.getRegion(), s.getAccessKey(), s.getSecretKey(), mapper, LlmTtsResponse.class, max, System::currentTimeMillis);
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
        this.costs = new CostService(router, props, metrics);
        this.sleeper = sleeper;
        this.random = random;
        this.cooldowns = new Cooldowns(props);
        var dq = props.getRouting().getDynamicQueue();
        if (dq.isEnabled() && (dq.getMaxWaiting() < 1 || dq.getMaxWaiting() > 64)) {
            throw new IllegalStateException("llmate.routing.dynamic-queue.max-waiting is required (1-64) when the dynamic queue is enabled");
        }
        this.dynamicQueue = !dq.isEnabled() ? null : new DynamicQueueAdmission(
                new com.llmate.routing.CongestionGate(com.llmate.routing.CongestionGate.Settings.defaults(dq.getMaxWaiting()),
                        System::currentTimeMillis), dq.getQueueTimeout(), System::currentTimeMillis, Thread::sleep);
        this.cooldowns.setCooldownListener(metrics::cooldown);
        router.setComplexityListener(metrics::complexity);
        router.setComplexityClassifier(this::classifyComplexity);
        router.setEmbedder((model, texts) -> embed(com.llmate.model.LlmEmbeddingRequest.of(null, model, texts)).getEmbeddings());
        router.setAutoRouteListener(metrics::autoRoute);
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
        if (props.getCache().isEnabled() && "disk".equalsIgnoreCase(props.getCache().getType())) {
            useDiskCaches(java.nio.file.Path.of(props.getCache().getDiskDirectory()));
        }
        if (props.getCache().isEnabled() && "s3".equalsIgnoreCase(props.getCache().getType())) {
            useS3Caches();
        }
        var sem = props.getCache().getSemantic();
        if (props.getCache().isEnabled() && sem.isEnabled()) {
            if (sem.getEmbeddingModel() == null || sem.getEmbeddingModel().isBlank()) {
                throw new IllegalStateException("llmate.cache.semantic.embedding-model is required when the semantic cache is enabled");
            }
            if ("pgvector".equalsIgnoreCase(sem.getType())) {
                if (sem.getUrl() == null || sem.getUrl().isBlank()) {
                    throw new IllegalStateException("llmate.cache.semantic.url is required when llmate.cache.semantic.type=pgvector");
                }
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
                this.semanticCache = new com.llmate.cache.PgVectorSemanticCache(
                        com.llmate.store.SharedStoreConfiguration.dataSource(sem.getUrl(), sem.getUser(), sem.getPassword()),
                        mapper, sem.getTable(), sem.getMaxEntries(), System::currentTimeMillis);
            } else {
                this.semanticCache = new com.llmate.cache.InMemorySemanticCache(sem.getMaxEntries(), System::currentTimeMillis);
            }
        }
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
        if (dynamicQueue != null) {
            metrics.bindDynamicQueueGauges(dynamicQueue.gate(), router.deployments());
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
        com.llmate.routing.tokenizer.Tokenizers.configure(props.getRouting().getTokenizers(),
                props.getRouting().getTokenizerProvider());
        this.contextWindow = new ContextWindowCheck(props.getRouting().getMaxInputTokens(),
                props.getRouting().getContextWindowTolerance(), router.deployments().catalog());
        this.targets = new TargetPreparation(router, props, this.contextWindow, this.cooldowns, this.costs);
        this.support = new CallLoopSupport(router, props, retryPolicy, fallbackChains, metrics, cooldowns, costs);
        this.nonChat = new NonChatCallLoop(router, registry, fallbackChains, metrics, retryPolicy, cooldowns,
                sleeper, random, support);
        this.streams = new StreamCallLoop(router, props, metrics, cooldowns, retryPolicy, fallbackChains, random,
                support, targets, costs, () -> responseCache);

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

    /** Cost for the decision log only: no metric is recorded. */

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
    static final class CallState {
        final LlmChatRequest processed;
        final List<String> keys;
        final String group;
        final Set<String> attempted = new LinkedHashSet<>();
        final AtomicInteger attempts = new AtomicInteger();
        int retries;
        int fallbackDepth;
        /** Set when a retryable failure was handed to a sibling deployment at once (counts as a retry, not a fallback). */
        boolean repick;
        /** Queue time left to the request for the dynamic queue, shared by its attempts. */
        final DynamicQueueAdmission.Budget queueBudget = new DynamicQueueAdmission.Budget();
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
        return support.measured(target, routed, () -> CallLoopSupport.withTimeout(target.resolvedProvider(), effectiveTimeout(target, routed),
                () -> target.adapter().chat(routed)));
    }

    private Duration effectiveTimeout(ProviderResolution target, LlmChatRequest routed) {
        Duration d = timeoutOverride(routed);
        return d != null ? d : support.defaultTimeout(target);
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

        // 1c. Semantic cache (similar prompt, same model / parameters), after an exact miss
        String semScope = null;
        float[] semVector = null;
        if (cacheKey != null && semanticCache != null) {
            semScope = com.llmate.cache.CacheKeys.chatScope(processed,
                    cc.namespace() != null ? cc.namespace() : props.getCache().getNamespace());
            semVector = semanticVector(processed);
            if (semVector != null && !cc.noCache()) {
                var sh = semanticCache.lookup(semScope, semVector, props.getCache().getSemantic().getThreshold());
                if (sh.isPresent()) {
                    LlmChatResponse h = sh.get().response();
                    h.setCacheHit(true);
                    h.setCacheKey(cacheKey);
                    h.setSemanticSimilarity(sh.get().similarity());
                    h.setCost(0.0);
                    h.setDurationMs(System.currentTimeMillis() - start);
                    metrics.cache(true, processed.getModel());
                    return h;
                }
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
        boolean withDetails = support.includeRouting(processed);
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
            // a dynamic-queue refusal ends the request: no fallback
            for (ProviderResolution next : DynamicQueueAdmission.isRejection(ex) ? List.<ProviderResolution>of()
                    : support.failoverTargets(kind, keys, primary, st.attempted, chatUsable(capable(st.processed)), router.effectiveTags(st.processed))) {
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
                    if (DynamicQueueAdmission.isRejection(hopError)) {
                        primaryError = hopError;
                        break;
                    }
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
        support.logDecision(st, primary, response == null ? null : served, primaryError, response == null ? null : response.getUsage());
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
        result.setSavings(costs.savingsOf(processed, result.getUsage(), result.getCost()));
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
            if (semVector != null) {
                var st2 = props.getCache().getSemantic();
                semanticCache.store(semScope, semVector, result, cc.ttl() != null ? cc.ttl()
                        : st2.getTtl() != null ? st2.getTtl() : props.getCache().getTtl());
            }
        }
        return result;
    }

    /** Embedding of the prompt for the semantic cache, through the router (its cost is counted); null when it cannot be had. */
    private float[] semanticVector(LlmChatRequest processed) {
        String text = com.llmate.cache.CacheKeys.promptText(processed);
        if (text.isEmpty()) {
            return null;
        }
        try {
            var r = embedWithMeta(com.llmate.model.LlmEmbeddingRequest.of(null,
                    props.getCache().getSemantic().getEmbeddingModel(), List.of(text))).value();
            return r == null || r.getEmbeddings() == null || r.getEmbeddings().isEmpty() ? null : r.getEmbeddings().get(0);
        } catch (RuntimeException e) {
            log.debug("LLMate: semantic cache skipped, embedding failed: {}", e.toString());
            return null;
        }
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
        return support.cooledPrimary(st.attempted, st.keys, primary, null, router.effectiveTags(st.processed));
    }

    /** True when the group of {@code target} has another deployment not yet attempted and not cooling down. */
    private boolean hasFreeSibling(ProviderResolution target, CallState st) {
        return support.hasFreeSibling(target, st.attempted, router.effectiveTags(st.processed), null);
    }

    /** Input / output cost of {@code usage} at the price of the target behind a served-by value; null when unpriced. */
    public CostCalculator.Cost costOfServed(String servedBy, com.llmate.model.LlmUsage usage) {
        return costs.costOfServed(servedBy, usage);
    }

    /** Cost of {@code n} generated images at the per-image price of the target behind {@code servedBy}; null when unpriced. */
    public Double imageCostOfServed(String servedBy, int n, String size, String quality) {
        return costs.imageCostOfServed(servedBy, n, size, quality);
    }

    public Double imageCostOfServed(String servedBy, int n) {
        return costs.imageCostOfServed(servedBy, n);
    }

    /** Cost of {@code chars} characters of speech input (per-million-character price); null when unpriced. */
    public Double characterCostOfServed(String servedBy, int chars) {
        return costs.characterCostOfServed(servedBy, chars);
    }

    /** Cost of {@code seconds} of transcribed audio at the per-second price of the target behind {@code servedBy}; null when unpriced. */
    public Double secondCostOfServed(String servedBy, double seconds) {
        return costs.secondCostOfServed(servedBy, seconds);
    }

    /** Adds the cost of a non-chat call (embedding, image, speech) to the budget windows of the target behind {@code servedBy}. */
    public void recordSpendOfServed(String servedBy, Double cost) {
        costs.recordSpendOfServed(servedBy, cost);
    }

    private CostCalculator.Cost adjusted(String provider, CostCalculator.Cost c) {
        return costs.adjusted(provider, c);
    }

    private Double costOf(ProviderResolution served, LlmChatResponse r, LlmChatRequest request) {
        return costs.costOf(served, r, request);
    }

    private void checkRequestBudget(LlmChatRequest request) {
        costs.checkRequestBudget(request, () -> router.resolve(request));
    }

    private void recordSpend(ProviderResolution served, double cost) {
        costs.recordSpend(served, cost);
    }

    private void recordRequestSpend(LlmChatRequest request, double cost) {
        costs.recordRequestSpend(request, cost);
    }

    private Optional<com.llmate.routing.ModelCatalog.Info> infoOf(ProviderResolution t) {
        return costs.infoOf(t);
    }

    private java.util.function.Predicate<ProviderResolution> chatUsable(java.util.function.Predicate<ProviderResolution> capable) {
        return targets.chatUsable(capable);
    }

    private java.util.function.Predicate<ProviderResolution> capable(LlmChatRequest r) {
        return targets.capable(r);
    }

    private List<java.util.Map<String, String>> annotated(LlmChatRequest request, List<java.util.Map<String, String>> in) {
        return targets.annotated(request, in);
    }

    private ProviderResolution capablePrimary(LlmChatRequest r, ProviderResolution primary) {
        return targets.capablePrimary(r, primary);
    }

    /** One target: attempt, and retry according to the policy. Throws the final typed failure. */
    private LlmChatResponse callWithRetries(CallState st, ProviderResolution target) {
        st.attempted.add(target.describe());
        LlmChatRequest routed = targets.prepare(st.attempted, target, st.processed);
        support.checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            int attemptNo = st.attempts.getAndIncrement();
            metrics.attempt(target.describe());
            // dynamic queue: a congested deployment holds the attempt; a refusal is terminal (thrown outside the try below)
            DynamicQueueAdmission.Ticket ticket = dynamicQueue == null ? null
                    : dynamicQueue.admit(st.queueBudget, target.describe(), queuePriority(st.processed));
            try {
                if (props.getTesting().isMocksEnabled()) {
                    Optional<LlmException> mock = MockFailures.forAttempt(routed, target.resolvedProvider(),
                            attemptNo);
                    if (mock.isPresent()) {
                        throw mock.get();
                    }
                }
                LlmChatResponse ok = chatWithTimeout(target, routed);
                if (ticket != null) {
                    ticket.success();
                }
                cooldowns.onSuccess(target.describe());
                return ok;
            } catch (RuntimeException ex) {
                if (CallLoopSupport.isCallerError(ex)) {
                    throw ex;
                }
                LlmException failure = support.classify(target.resolvedProvider(), ex);
                metrics.failure(target.resolvedProvider(), target.group(), failure.failureKind());
                if (ticket != null) {
                    if (DynamicQueueAdmission.isOverload(failure)) {
                        ticket.overloaded(failure.retryAfter()); // the queue handles the overload: no cooldown
                    } else {
                        ticket.otherFailure();
                    }
                }
                if (ticket == null || !DynamicQueueAdmission.isOverload(failure)) {
                    cooldowns.onFailure(target.describe(), failure);
                }
                int budget = support.retryBudget(st.retriesOverride, target, st.group, failure);
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, support.retryContext(st))) {
                    if (support.immediateRepick(target, failure, hasFreeSibling(target, st))) {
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
            } finally {
                if (ticket != null) {
                    ticket.close();
                }
            }
        }
    }

    private int queuePriority(LlmChatRequest r) {
        try {
            return com.llmate.routing.AdmissionQueue.priorityOf(
                    r.getProviderOptions() == null ? null : r.getProviderOptions().get("priority"),
                    props.getRouting().getQueue().getDefaultPriority());
        } catch (IllegalArgumentException e) {
            return props.getRouting().getQueue().getDefaultPriority();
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

    /** As {@link #chatStreamWithFallback}, also telling the primary target the stream starts on. Blocks while queued. */
    public StreamPlan chatStreamPlan(LlmChatRequest request) {
        StreamStart s = startStream(request);
        if (s.cached() != null) {
            return s.cached();
        }
        checkRequestBudget(s.processed());
        router.admit(s.processed());
        return planStream(s);
    }

    /**
     * As {@link #chatStreamPlan}, but a queued stream holds no thread: the plan is emitted once the request may go (or
     * fails with a 429 when the queue wait ran out). A cache hit is emitted at once.
     */
    public Mono<StreamPlan> chatStreamPlanAsync(LlmChatRequest request) {
        return Mono.defer(() -> {
            StreamStart s = startStream(request);
            if (s.cached() != null) {
                return Mono.just(s.cached());
            }
            checkRequestBudget(s.processed());
            return router.admitAsync(s.processed()).then(Mono.fromCallable(() -> planStream(s)));
        });
    }

    /** What a stream knows before admission: the processed request, its cache key, and a cache hit (as a plan) if any. */
    private record StreamStart(LlmChatRequest processed, com.llmate.cache.CacheControls cc, String cacheKey, StreamPlan cached) {
    }

    private StreamStart startStream(LlmChatRequest request) {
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
                    return new StreamStart(processed, cc, cacheKey,
                            new StreamPlan("cache", Flux.fromIterable(StreamCallLoop.replayChunks(hit.get()))));
                }
                metrics.cache(false, processed.getModel());
            }
        }
        return new StreamStart(processed, cc, cacheKey, null);
    }

    /** The plan of an admitted stream: the primary target, the run and its settlement and logging. */
    private StreamPlan planStream(StreamStart s) {
        LlmChatRequest processed = s.processed();
        com.llmate.cache.CacheControls cc = s.cc();
        String cacheKey = s.cacheKey();
        ProviderResolution primary = capablePrimary(processed, router.resolve(processed));
        CallState st = new CallState(processed, router.lookupKeys(processed, primary),
                processed.getModel() != null ? processed.getModel() : primary.describe());
        if (support.includeRouting(processed) || log.isDebugEnabled() || metrics.hasListeners()) {
            st.candidates = annotated(processed, router.candidatesOf(processed, primary));
        }
        StreamCallLoop.StreamRun run = streams.new StreamRun(st);
        long started = System.currentTimeMillis();
        LlmException cooled = cooledPrimary(st, primary);
        Flux<LlmStreamChunk> flux = cooled != null ? run.skipCooled(primary, cooled) : run.attempt(primary, 0);
        if (cacheKey != null && !cc.noStore()) {
            flux = streams.recordForCache(flux, run, cacheKey, cc);
        }
        if (support.includeRouting(processed)) {
            // on failure the summary still goes out, then the error (the stream ends as it did without the summary)
            flux = flux.onErrorResume(e -> Flux.concat(Flux.just(streams.routingChunk(st, run, started)), Flux.error(e)))
                    .concatWith(Flux.defer(() -> Flux.just(streams.routingChunk(st, run, started))));
        }
        boolean summary = support.includeRouting(processed);
        return new StreamPlan(primary.describe(), flux
                .doOnComplete(() -> {
                    if (!summary) {
                        streams.settleStreamCost(st, run); // with the summary, the routing chunk settles it
                    }
                    streams.logStreamDecision(st, primary, run.lastTarget, null, run.usage);
                })
                .doOnError(e -> streams.logStreamDecision(st, primary, null,
                        e instanceof LlmException le ? le : null, null)));
    }

    // -- Non-chat endpoints (same call loop: resolve, retry, fallback) --------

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
                    inputs.get(i), props.getCache().getNamespace(), request.getDimensions());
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
                missing.stream().map(inputs::get).toList(), request.getTenantId(), request.getSessionId(),
                request.getDimensions(), request.getUser());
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
        return router.deployments().withBatchSize(inputs, () -> nonChat.callOpMeta(LlmCapability.EMBEDDINGS, request.getProvider(),
                request.getModel(), numRetries, timeout, tags, request.getSessionId(), r -> {
            if (request.getModel() == null || request.getModel().isBlank()) {
                // legacy behaviour: a provider alone resolves to that provider's default model
                r = router.resolve(request.getProvider(), null);
            }
            return r.adapter().embed(new LlmEmbeddingRequest(r.resolvedProvider(), r.resolvedModel(),
                    request.getInputs(), request.getTenantId(), request.getSessionId(), request.getDimensions(), request.getUser(),
                    request.getWireBody()));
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
                    new java.util.ArrayList<>(part), request.getTenantId(), request.getSessionId(),
                    request.getDimensions(), request.getUser()), numRetries, timeout, tags);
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
        return nonChat.callOpMeta(LlmCapability.IMAGE_GENERATION, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmImageRequest routed = new LlmImageRequest(r.resolvedProvider(), request.getPrompt(),
                    modelOr(r, request.getModel()), request.getN(), request.getSize(), request.getQuality(),
                    request.getStyle(), request.getOptions(), request.getWireBody());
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
                request.getResponseFormat(), request.getInstructions());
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
        return nonChat.callOpMeta(LlmCapability.AUDIO_TTS, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmTtsRequest routed = new LlmTtsRequest(r.resolvedProvider(), modelOr(r, request.getModel()),
                    request.getInput(), request.getVoice(), request.getSpeed(), request.getResponseFormat(), request.getInstructions());
            return r.adapter().textToSpeech(routed);
        });
    }

    /** As above with routing tags: the non-chat call loop (retries, fallbacks, cooldowns, queue). Not cached. */
    public OpResult<LlmTranscriptionResponse> transcribeWithMeta(LlmTranscriptionRequest request, Integer numRetries,
            Double timeout, Set<String> tags) {
        return nonChat.callOpMeta(LlmCapability.AUDIO_TRANSCRIPTION, request.getProvider(), request.getModel(), numRetries, timeout,
                tags, r -> {
                    LlmTranscriptionRequest routed = new LlmTranscriptionRequest(r.resolvedProvider(),
                            modelOr(r, request.getModel()), request.getAudioResource(), request.getLanguage(),
                            request.getPrompt(), request.getResponseFormat(), request.getTemperature());
                    return r.adapter().transcribe(routed);
                });
    }

    /**
     * Forwards an OpenAI endpoint as is to an {@code openai-passthrough} deployment of the model group (non-wire siblings are
     * skipped): the non-chat call loop, so cooldowns, retries and fallbacks to other wire deployments apply. Not cached.
     */
    public OpResult<LlmPassthroughResponse> passthroughWithMeta(String model, LlmPassthroughRequest request, Set<String> tags) {
        return passthroughWithMeta(model, request, tags, null);
    }

    /** As above; {@code pinnedDeployment} (id of the deployment that created an object) is called alone, without fallback. */
    public OpResult<LlmPassthroughResponse> passthroughWithMeta(String model, LlmPassthroughRequest request, Set<String> tags,
            String pinnedDeployment) {
        if (pinnedDeployment != null) {
            String own = router.deployments().deploymentOfServedBy(pinnedDeployment)
                    .map(com.llmate.routing.Deployment::model).orElse(null);
            return nonChat.callOpMeta(LlmCapability.PASSTHROUGH, pinnedDeployment, null, null, null, tags,
                    r -> r.adapter().passthrough(request.forModel(own)));
        }
        return nonChat.callOpMeta(LlmCapability.PASSTHROUGH, null, model, null, null, tags,
                r -> r.adapter().passthrough(request.forModel(r.resolvedModel())));
    }

    /** Translate audio to English text: the non-chat call loop, like transcription (retries, fallbacks, cooldowns). Not cached. */
    public OpResult<LlmTranscriptionResponse> translateWithMeta(LlmTranscriptionRequest request, Integer numRetries,
            Double timeout, Set<String> tags) {
        return nonChat.callOpMeta(LlmCapability.AUDIO_TRANSCRIPTION, request.getProvider(), request.getModel(), numRetries,
                timeout, tags, r -> {
                    LlmTranscriptionRequest routed = new LlmTranscriptionRequest(r.resolvedProvider(),
                            modelOr(r, request.getModel()), request.getAudioResource(), null,
                            request.getPrompt(), request.getResponseFormat(), request.getTemperature());
                    return r.adapter().translate(routed);
                });
    }

    /**
     * Cost of a transcription (LiteLLM {@code cost/transcription}): per second of audio when the response gives its
     * duration; null when the duration or the price is unknown (the audio is not decoded to measure it).
     */
    public Double transcriptionCostOfServed(String servedBy, LlmTranscriptionResponse response) {
        if (response == null) {
            return null;
        }
        if (response.getTokenUsage() != null) {
            Double byTokens = costs.tokenTranscriptionCostOfServed(servedBy, response.getTokenUsage());
            if (byTokens != null) {
                return byTokens;
            }
        }
        if (response.getDuration() == null || response.getDuration() <= 0) {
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
        return nonChat.callOpMeta(LlmCapability.MODERATION, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmModerationRequest routed = new LlmModerationRequest(r.resolvedProvider(),
                    modelOr(r, request.getModel()), request.getInput(), request.getInputParts());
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
            String before = current == null ? null : String.valueOf(current.getChoices());
            current = filter.postProcess(request, current, durationMs);
            if (current != null && current.getWireBody() != null && !String.valueOf(current.getChoices()).equals(before)) {
                // a post-processor rewrote the answer: the upstream body is stale, the adapted shape is built instead
                current.setWireBody(null);
            }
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
