package com.llmate.gateway;

import com.llmate.filter.LlmRequestFilter;
import com.llmate.filter.RetryFilter;
import com.llmate.memory.LlmChatMemoryService;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.LlmRouter;
import com.llmate.routing.ProviderResolution;
import io.github.resilience4j.retry.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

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
 * <li>Resilience4j Retry wraps the provider call</li>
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
    private final Optional<Retry> retry;
    private final LlmChatMemoryService memory;

    public LlmGateway(LlmRouter router,
            ProviderRegistry registry,
            List<LlmRequestFilter> filters,
            Optional<RetryFilter> retryFilter,
            LlmChatMemoryService memory) {
        this.router = router;
        this.registry = registry;

        // Sort filters by order() -- runs lowest first
        List<LlmRequestFilter> sorted = new ArrayList<>(filters);
        Collections.sort(sorted);
        this.filters = Collections.unmodifiableList(sorted);

        this.retry = retryFilter.map(RetryFilter::getRetry);
        this.memory = memory;

        log.info("LLMate Gateway initialized | filters={} retry={} memory={}",
                filters.size(), retry.isPresent() ? "enabled" : "disabled", "enabled");
    }

    // -- Blocking Chat -----------------------------------------------

    /**
     * Synchronous (blocking) chat completion.
     */
    public LlmChatResponse chat(LlmChatRequest request) {
        long start = System.currentTimeMillis();

        // 1. Pre-process through all filters
        LlmChatRequest processed = applyPreProcessors(request);

        // 2. Route to a concrete provider + model
        ProviderResolution resolution = router.resolve(processed);
        LlmChatRequest routed = processed.withProviderAndModel(
                resolution.resolvedProvider(), resolution.resolvedModel());

        log.debug("LLMate -> {}", resolution.describe());

        // 3. Execute with optional retry wrapping
        LlmChatResponse response;
        try {
            Supplier<LlmChatResponse> call = () -> resolution.adapter().chat(routed);
            response = retry.map(r -> Retry.decorateSupplier(r, call).get()).orElseGet(call);
        } catch (Exception ex) {
            long duration = System.currentTimeMillis() - start;
            applyErrorHandlers(routed, ex, duration);
            throw ex;
        }

        // 4. Post-process through all filters
        long duration = System.currentTimeMillis() - start;
        return applyPostProcessors(routed, response, duration);
    }

    // -- Streaming Chat -------------------------------------------

    /**
     * Reactive streaming chat -- returns a cold Flux of token chunks.
     */
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        return chatStreamWithFallback(request);
    }

    public Flux<LlmStreamChunk> chatStreamWithFallback(LlmChatRequest request) {
        LlmChatRequest processed = applyPreProcessors(request);
        ProviderResolution primary = router.resolve(processed);
        return executeStreamWithFallback(processed, primary, 0);
    }

    private Flux<LlmStreamChunk> executeStreamWithFallback(LlmChatRequest request, ProviderResolution resolution, int attempt) {
        LlmChatRequest routed = request.withProviderAndModel(resolution.resolvedProvider(), resolution.resolvedModel());
        log.debug("LLMate stream [attempt={}] -> {}", attempt, resolution.describe());

        return resolution.adapter().chatStream(routed)
                .onErrorResume(ex -> {
                    log.warn("Stream failure on {} (attempt {}): {}", resolution.resolvedProvider(), attempt, ex.getMessage());
                    List<ProviderResolution> fallbacks = router.resolveFallbacks();
                    if (attempt < fallbacks.size()) {
                        ProviderResolution nextFb = fallbacks.get(attempt);
                        LlmStreamChunk marker = LlmStreamChunk.builder()
                                .deltaContent("")
                                .provider(nextFb.resolvedProvider())
                                .model(nextFb.resolvedModel())
                                .providerOptions(Collections.singletonMap("fallback_notice", "Primary provider unavailable — switched to " + nextFb.resolvedProvider()))
                                .build();
                        return Flux.just(marker).concatWith(executeStreamWithFallback(request, nextFb, attempt + 1));
                    }
                    return Flux.error(ex);
                });
    }

    // -- Embeddings -----------------------------------------------

    /**
     * Generate vector embeddings for the given inputs.
     */
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        LlmChatRequest proxy = LlmChatRequest.builder()
                .provider(request.getProvider())
                .model(request.getModel())
                .tenantId(request.getTenantId())
                .userMessage("embed-routing-proxy")
                .build();
        ProviderResolution resolution = router.resolve(proxy);

        LlmEmbeddingRequest routed = new LlmEmbeddingRequest(
                resolution.resolvedProvider(),
                resolution.resolvedModel(),
                request.getInputs(),
                request.getTenantId());
        log.debug("LLMate embed -> {}", resolution.describe());
        return resolution.adapter().embed(routed);
    }

    // -- Image Generation -----------------------------------------

    /**
     * Generate images from a text prompt.
     */
    public LlmImageResponse generateImage(LlmImageRequest request) {
        LlmProviderAdapter adapter = resolveByProvider(request.getProvider(), LlmCapability.IMAGE_GENERATION);
        log.debug("LLMate image -> {}", adapter.providerId());
        return adapter.generateImage(request);
    }

    // -- Audio Transcription --------------------------------------

    /**
     * Transcribe audio to text.
     */
    public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        LlmProviderAdapter adapter = resolveByProvider(request.getProvider(), LlmCapability.AUDIO_TRANSCRIPTION);
        log.debug("LLMate transcribe -> {}", adapter.providerId());
        return adapter.transcribe(request);
    }

    // -- Text-to-Speech -------------------------------------------

    /**
     * Convert text to speech audio.
     */
    public LlmTtsResponse textToSpeech(LlmTtsRequest request) {
        LlmProviderAdapter adapter = resolveByProvider(request.getProvider(), LlmCapability.AUDIO_TTS);
        log.debug("LLMate tts -> {}", adapter.providerId());
        return adapter.textToSpeech(request);
    }

    // -- Moderation -----------------------------------------------

    /**
     * Moderate content for safety violations.
     */
    public LlmModerationResponse moderate(LlmModerationRequest request) {
        LlmProviderAdapter adapter = resolveByProvider(request.getProvider(), LlmCapability.MODERATION);
        log.debug("LLMate moderate -> {}", adapter.providerId());
        return adapter.moderate(request);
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
