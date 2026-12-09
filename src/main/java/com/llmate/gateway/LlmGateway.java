package com.llmate.gateway;

import com.llmate.filter.LlmRequestFilter;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.routing.ContextWindowCheck;
import com.llmate.routing.Cooldowns;
import com.llmate.routing.FallbackChains;
import com.llmate.routing.MockFailures;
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
    private com.llmate.routing.HealthChecker healthChecker;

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
        router.setCoolingDownCheck(cooldowns::isCoolingDown);
        router.deployments().groups().forEach(g -> router.deployments().deployments(g)
                .forEach(d -> {
                    cooldowns.setKeyCooldown(d.id(), d.cooldownTime());
                    if (router.deployments().deployments(g).size() == 1) {
                        cooldowns.markSolo(d.id());
                    }
                }));
        if (props.getRouting().getHealthCheck().isEnabled()) {
            healthChecker = new com.llmate.routing.HealthChecker(registry, cooldowns, props);
            healthChecker.start();
        }
        this.contextWindow = new ContextWindowCheck(props.getRouting().getMaxInputTokens(),
                props.getRouting().getContextWindowTolerance());

        log.info("LLMate Gateway initialized | filters={} retries(default)={} maxFallbacks={}",
                filters.size(), props.getRouting().getRetry().getNumRetries() != null
                        ? props.getRouting().getRetry().getNumRetries()
                        : props.getResilience().getRetryMaxAttempts() - 1,
                fallbackChains.maxFallbacks());
    }

    /** One DEBUG line summarising the routing decision of a blocking or streaming chat call. */
    private void logDecision(CallState st, ProviderResolution primary, ProviderResolution served, LlmException error) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug(new RoutingDecision("chat", st.group, st.keys, primary.describe(), List.copyOf(st.attempted),
                served == null ? null : served.describe(), st.fallbackDepth, st.retries,
                error == null ? null : error.failureKind()).toLogLine());
    }

    /** One DEBUG line summarising the routing decision of a non-chat call. */
    private void logOpDecision(LlmCapability cap, String group, List<String> keys, ProviderResolution primary,
                               Set<String> attempted, String served, int fallbackDepth, int retries, LlmException error) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug(new RoutingDecision(cap.name(), group, keys, primary.describe(), List.copyOf(attempted), served,
                fallbackDepth, retries, error == null ? null : error.failureKind()).toLogLine());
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
     * (not for context-window / content-policy failures, which another deployment of the same model would repeat),
     * then the fallback chain of the failure kind.
     */
    private List<ProviderResolution> failoverTargets(LlmFailureKind kind, List<String> keys, ProviderResolution primary,
            Set<String> attempted, java.util.function.Predicate<ProviderResolution> extra,
            Set<String> tags) {
        List<ProviderResolution> out = new java.util.ArrayList<>();
        if (kind != LlmFailureKind.CONTEXT_WINDOW_EXCEEDED && kind != LlmFailureKind.CONTENT_POLICY) {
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

    /** Failure memory (disabled unless {@code llmate.routing.cooldown.enabled}). */
    @jakarta.annotation.PreDestroy
    void stopHealthChecker() {
        if (healthChecker != null) {
            healthChecker.close();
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
        /** Per-request {@code providerOptions.num_retries}, or null. */
        Integer retriesOverride;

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
        return measured(target, () -> withTimeout(target.resolvedProvider(), timeoutOverride(routed),
                () -> target.adapter().chat(routed)));
    }

    /** Counts the call as in flight on its deployment and records its latency when it succeeds. */
    private <T> T measured(ProviderResolution target, java.util.function.Supplier<T> call) {
        var stats = router.deployments().stats();
        String key = target.describe();
        long t0 = System.nanoTime();
        stats.begin(key);
        long latency = -1;
        try {
            T r = call.get();
            latency = (System.nanoTime() - t0) / 1_000_000;
            if (r instanceof com.llmate.model.LlmChatResponse cr && cr.getUsage() != null) {
                stats.addTokens(key, cr.getUsage().getTotalTokens());
            }
            return r;
        } finally {
            stats.end(key, latency);
        }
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
        return sec != null && sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
    }

    /** Per-request {@code providerOptions.timeout} in seconds (number or numeric string), or null. */
    public static Duration timeoutOverride(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null) {
            return null;
        }
        Object v = r.getProviderOptions().get("timeout");
        double sec;
        if (v instanceof Number n) {
            sec = n.doubleValue();
        } else if (v instanceof String str) {
            try {
                sec = Double.parseDouble(str.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
    }

    /**
     * Per-request {@code providerOptions.stream_timeout} (LiteLLM {@code stream_timeout}), seconds: maximum wait for
     * the first chunk of a stream. Falls back to {@code timeout} when absent.
     */
    public static Duration streamTimeoutOverride(LlmChatRequest r) {
        if (r != null && r.getProviderOptions() != null && r.getProviderOptions().get("stream_timeout") != null) {
            Object v = r.getProviderOptions().get("stream_timeout");
            try {
                double sec = v instanceof Number n ? n.doubleValue() : Double.parseDouble(v.toString().trim());
                return sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return timeoutOverride(r);
    }

    /** Per-request retry override ({@code providerOptions.num_retries}, LiteLLM {@code num_retries}). */
    static Integer retriesOverride(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null) {
            return null;
        }
        Object v = r.getProviderOptions().get("num_retries");
        if (v instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (v instanceof String str) {
            try {
                return Math.max(0, Integer.parseInt(str.trim()));
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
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

        // 2. Route to a concrete provider + model
        ProviderResolution primary = router.resolve(processed);
        List<String> keys = router.lookupKeys(processed, primary);
        CallState st = new CallState(processed, keys,
                processed.getModel() != null ? processed.getModel() : primary.describe());
        log.debug("LLMate -> {}", primary.describe());

        // 3. Execute: primary, then the fallback chain of the failure kind
        ProviderResolution served = primary;
        LlmChatResponse response = null;
        LlmException primaryError = null;
        try {
            response = callWithRetries(st, primary);
        } catch (LlmException ex) {
            primaryError = ex;
            LlmFailureKind kind = ex.failureKind();
            ProviderResolution from = primary;
            for (ProviderResolution next : failoverTargets(kind, keys, primary, st.attempted, null, router.effectiveTags(st.processed))) {
                if (st.fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                st.fallbackDepth++;
                metrics.fallback(from.describe(), next.describe(), kind);
                log.warn("LLMate fallback #{}: {} -> {} after {}", st.fallbackDepth, from.describe(),
                        next.describe(), kind);
                try {
                    response = callWithRetries(st, next);
                    served = next;
                    break;
                } catch (LlmException hopError) {
                    primaryError.addSuppressed(hopError);
                    from = next;
                }
            }
        }

        if (response != null) {
            router.rePin(st.processed, served);
        }
        logDecision(st, primary, response == null ? null : served, primaryError);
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
        metrics.served(served.describe(), st.fallbackDepth);
        return result;
    }

    /** Hard limits: refuse a saturated deployment before calling it (no retry, no cooldown; the chain moves on). */
    private void checkHardLimit(ProviderResolution target) {
        if (props.getRouting().isHardLimits() && router.deployments().limitReached(target.describe())) {
            throw new LlmRateLimitException("Deployment " + target.describe() + " is at its configured limit");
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

    /** One target: attempt, and retry according to the policy. Throws the final typed failure. */
    private LlmChatResponse callWithRetries(CallState st, ProviderResolution target) {
        st.attempted.add(target.describe());
        LlmChatRequest routed = applyFallbackOverride(st, target, st.processed.withProviderAndModel(
                target.resolvedProvider(), target.resolvedModel()));
        contextWindow.check(routed, target.resolvedProvider(), target.resolvedModel());
        checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            int attemptNo = st.attempts.getAndIncrement();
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
                metrics.failure(target.resolvedProvider(), failure.failureKind());
                cooldowns.onFailure(target.describe(), failure);
                int budget = st.retriesOverride != null ? st.retriesOverride
                        : retryPolicy.budget(st.group, failure.failureKind());
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, retryContext(st))) {
                    Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                    log.warn("LLMate retry {}/{} on {} in {} ms after {}", retriesDone + 1, budget,
                            target.describe(), wait.toMillis(), failure.failureKind());
                    metrics.retry(target.resolvedProvider(), failure.failureKind());
                    metrics.retryWait(target.resolvedProvider(), failure.failureKind(), wait);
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
        LlmChatRequest processed = router.preRoute(applyPreProcessors(request));
        ProviderResolution primary = router.resolve(processed);
        CallState st = new CallState(processed, router.lookupKeys(processed, primary),
                processed.getModel() != null ? processed.getModel() : primary.describe());
        StreamRun run = new StreamRun(st);
        return run.attempt(primary, 0)
                .doOnComplete(() -> logStreamDecision(st, primary, run.lastTarget, null))
                .doOnError(e -> logStreamDecision(st, primary, null,
                        e instanceof LlmException le ? le : null));
    }

    /** DEBUG decision line for a streaming call (same format as the blocking one). */
    private void logStreamDecision(CallState st, ProviderResolution primary, ProviderResolution served,
                                   LlmException error) {
        if (error == null) {
            router.rePin(st.processed, served);
        }
        logDecision(st, primary, served, error);
    }

    /** State and recursion of one streaming request. */
    private final class StreamRun {
        private final CallState st;
        private final StringBuilder emitted = new StringBuilder();
        private volatile boolean contentSent;
        private LlmException firstError;
        /** Target of the latest attempt: the one that served the stream when it completes. */
        volatile ProviderResolution lastTarget;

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
                LlmChatRequest routed = applyFallbackOverride(st, target, base.withProviderAndModel(
                        target.resolvedProvider(), target.resolvedModel()));
                contextWindow.check(routed, target.resolvedProvider(), target.resolvedModel());
                int attemptNo = st.attempts.getAndIncrement();
                if (props.getTesting().isMocksEnabled()) {
                    Optional<LlmException> mock = MockFailures.forAttempt(routed, target.resolvedProvider(),
                            attemptNo);
                    if (mock.isPresent()) {
                        return Flux.<LlmStreamChunk>error(mock.get());
                    }
                }
                Flux<LlmStreamChunk> upstream = target.adapter().chatStream(routed);
                Duration firstChunkLimit = streamTimeoutOverride(routed);
                if (firstChunkLimit != null) {
                    // bounds the wait for the FIRST chunk only; later gaps are not limited
                    upstream = upstream.timeout(reactor.core.publisher.Mono.delay(firstChunkLimit),
                            c -> reactor.core.publisher.Mono.never())
                            .onErrorMap(java.util.concurrent.TimeoutException.class,
                                    e -> new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                                            "No stream chunk after " + firstChunkLimit.toMillis() + " ms", 408));
                }
                var stats = router.deployments().stats();
                String statKey = target.describe();
                long t0 = System.nanoTime();
                long[] firstChunkMs = { -1 };
                upstream = upstream.doOnSubscribe(x -> stats.begin(statKey))
                        .doOnNext(c -> {
                            if (firstChunkMs[0] < 0) {
                                firstChunkMs[0] = (System.nanoTime() - t0) / 1_000_000;
                            }
                        })
                        .doFinally(sig -> stats.end(statKey, firstChunkMs[0]));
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
            metrics.failure(target.resolvedProvider(), failure.failureKind());
            cooldowns.onFailure(target.describe(), failure);
            log.warn("Stream failure on {} ({}): {}", target.describe(), failure.failureKind(),
                    failure.getMessage());

            if (!contentSent) {
                int budget = st.retriesOverride != null ? st.retriesOverride
                        : retryPolicy.budget(st.group, failure.failureKind());
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, retryContext(st))) {
                    Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                    metrics.retry(target.resolvedProvider(), failure.failureKind());
                    metrics.retryWait(target.resolvedProvider(), failure.failureKind(), wait);
                    st.retries++;
                    return attempt(target, retriesDone + 1).delaySubscription(wait);
                }
            } else if (!props.getRouting().isMidStreamFallback()) {
                return Flux.error(failure);
            }

            if (firstError == null) {
                firstError = failure;
            } else {
                firstError.addSuppressed(failure);
            }
            for (ProviderResolution nx : failoverTargets(firstError.failureKind(), st.keys, target,
                    st.attempted, null, router.effectiveTags(st.processed))) {
                if (st.fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                st.fallbackDepth++;
                metrics.fallback(target.describe(), nx.describe(), firstError.failureKind());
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
    public record OpResult<R>(R value, String servedBy, int fallbackDepth, int retries, List<String> attempted) { }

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
        int fallbackDepth = 0;
        int[] retries = new int[1];
        log.debug("LLMate {} -> {}", cap, primary.describe());
        try {
            R v = opWithRetries(group, keys, attempted, primary, invoke, retries, override, limit);
            logOpDecision(cap, group, keys, primary, attempted, primary.describe(), 0, retries[0], null);
            return new OpResult<>(v, primary.describe(), 0, retries[0], List.copyOf(attempted));
        } catch (LlmException first) {
            ProviderResolution from = primary;
            for (ProviderResolution next : failoverTargets(first.failureKind(), keys, primary,
                    attempted, r -> r.adapter().supports(cap), router.effectiveTags(tags))) {
                if (fallbackDepth >= fallbackChains.maxFallbacks()) {
                    break;
                }
                fallbackDepth++;
                metrics.fallback(from.describe(), next.describe(), first.failureKind());
                log.warn("LLMate {} fallback #{}: {} -> {}", cap, fallbackDepth, from.describe(), next.describe());
                try {
                    R r = opWithRetries(group, keys, attempted, next, invoke, retries, override, limit);
                    metrics.served(next.describe(), fallbackDepth);
                    logOpDecision(cap, group, keys, primary, attempted, next.describe(), fallbackDepth, retries[0], null);
                    return new OpResult<>(r, next.describe(), fallbackDepth, retries[0], List.copyOf(attempted));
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
            Duration limit) {
        attempted.add(target.describe());
        checkHardLimit(target);
        int retriesDone = 0;
        while (true) {
            try {
                R r = measured(target, () -> withTimeout(target.resolvedProvider(), limit, () -> invoke.apply(target)));
                cooldowns.onSuccess(target.describe());
                if (retriesDone == 0 && attempted.size() == 1) {
                    metrics.served(target.describe(), 0);
                }
                return r;
            } catch (RuntimeException ex) {
                if (isCallerError(ex)) {
                    throw ex;
                }
                LlmException failure = classify(target.resolvedProvider(), ex);
                metrics.failure(target.resolvedProvider(), failure.failureKind());
                cooldowns.onFailure(target.describe(), failure);
                RetryPolicy.Context ctx = RetryPolicy.Context.single(
                        fallbackChains.hasContextWindowChain(keys),
                        fallbackChains.hasContentPolicyChain(keys),
                        fallbackChains.hasRegularChain(keys));
                int budget = override != null ? override : retryPolicy.budget(group, failure.failureKind());
                if (retriesDone < budget && retryPolicy.shouldRetry(failure, ctx)) {
                    Duration wait = retryPolicy.backoff(failure, retriesDone, random);
                    metrics.retry(target.resolvedProvider(), failure.failureKind());
                    metrics.retryWait(target.resolvedProvider(), failure.failureKind(), wait);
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
        return callOpMeta(LlmCapability.EMBEDDINGS, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            if (request.getModel() == null || request.getModel().isBlank()) {
                // legacy behaviour: a provider alone resolves to that provider's default model
                r = router.resolve(request.getProvider(), null);
            }
            return r.adapter().embed(new LlmEmbeddingRequest(r.resolvedProvider(), r.resolvedModel(),
                    request.getInputs(), request.getTenantId()));
        });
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
        return callOpMeta(LlmCapability.AUDIO_TRANSCRIPTION, request.getProvider(), request.getModel(), numRetries, timeout, r -> {
            LlmTranscriptionRequest routed = new LlmTranscriptionRequest(r.resolvedProvider(),
                    modelOr(r, request.getModel()), request.getAudioResource(), request.getLanguage(),
                    request.getPrompt(), request.getResponseFormat(), request.getTemperature());
            return r.adapter().transcribe(routed);
        });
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
        return callOpMeta(LlmCapability.AUDIO_TTS, request.getProvider(), request.getModel(), numRetries, timeout, tags, r -> {
            LlmTtsRequest routed = new LlmTtsRequest(r.resolvedProvider(), modelOr(r, request.getModel()),
                    request.getInput(), request.getVoice(), request.getSpeed(), request.getResponseFormat());
            return r.adapter().textToSpeech(routed);
        });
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
