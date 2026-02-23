package com.llmate.gateway;

import com.llmate.filter.LlmRequestFilter;
import com.llmate.filter.RetryFilter;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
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
 * <p>Inject this bean wherever you need AI capabilities:
 * <pre>
 * {@literal @}Autowired
 * private LlmGateway gateway;
 *
 * // ── Blocking chat ──
 * String answer = gateway.chat(
 *     LlmChatRequest.builder()
 *         .model("fast")                          // alias → openai/gpt-4o-mini
 *         .systemMessage("You are a Java expert.")
 *         .userMessage("What is a record in Java 21?")
 *         .build()
 * ).firstContent();
 *
 * // ── Streaming (Server-Sent Events) ──
 * Flux{@literal <}String{@literal >} tokens = gateway.chatStream(request)
 *     .filter(chunk -> !chunk.finished())
 *     .map(LlmStreamChunk::deltaContent);
 *
 * // ── Async ──
 * CompletableFuture{@literal <}LlmChatResponse{@literal >} future = gateway.chatAsync(request);
 *
 * // ── Embeddings ──
 * float[] vector = gateway.embed(LlmEmbeddingRequest.single("openai", "text-embedding-3-small", "Hello"))
 *     .firstEmbedding();
 * </pre>
 *
 * <h3>Execution pipeline:</h3>
 * <ol>
 *   <li>All {@link LlmRequestFilter#preProcess} run in order</li>
 *   <li>{@link LlmRouter} resolves provider + model</li>
 *   <li>Resilience4j Retry wraps the provider call</li>
 *   <li>{@link LlmProviderAdapter#chat} (or stream/embed) is invoked</li>
 *   <li>All {@link LlmRequestFilter#postProcess} run in order</li>
 * </ol>
 */
@Component
public class LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final LlmRouter              router;
    private final List<LlmRequestFilter> filters;
    private final Optional<Retry>        retry;

    public LlmGateway(LlmRouter router,
                      List<LlmRequestFilter> filters,
                      Optional<RetryFilter> retryFilter) {
        this.router = router;

        // Sort filters by order() — runs lowest first
        List<LlmRequestFilter> sorted = new ArrayList<>(filters);
        Collections.sort(sorted);
        this.filters = Collections.unmodifiableList(sorted);

        this.retry = retryFilter.map(RetryFilter::getRetry);

        log.info("LLMate Gateway initialized | filters={} retry={}",
            filters.size(), retry.isPresent() ? "enabled" : "disabled");
    }

    // ── Blocking Chat ─────────────────────────────────────────

    /**
     * Synchronous (blocking) chat completion.
     *
     * @param request the chat request (provider/model/messages/etc.)
     * @return the complete response from the provider
     */
    public LlmChatResponse chat(LlmChatRequest request) {
        long start = System.currentTimeMillis();

        // 1. Pre-process through all filters
        LlmChatRequest processed = applyPreProcessors(request);

        // 2. Route to a concrete provider + model
        ProviderResolution resolution = router.resolve(processed);
        LlmChatRequest routed = processed.withProviderAndModel(
            resolution.resolvedProvider(), resolution.resolvedModel());

        log.debug("LLMate → {}", resolution.describe());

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

    // ── Streaming Chat ────────────────────────────────────────

    /**
     * Reactive streaming chat — returns a cold Flux of token chunks.
     * Use with Spring WebFlux or subscribe directly.
     *
     * @param request the chat request
     * @return Flux of stream chunks (one per token/delta)
     */
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        LlmChatRequest processed  = applyPreProcessors(request);
        ProviderResolution resolution = router.resolve(processed);
        LlmChatRequest routed = processed.withProviderAndModel(
            resolution.resolvedProvider(), resolution.resolvedModel());

        log.debug("LLMate stream → {}", resolution.describe());
        return resolution.adapter().chatStream(routed);
    }

    // ── Embeddings ────────────────────────────────────────────

    /**
     * Generate vector embeddings for the given inputs.
     *
     * @param request embedding request with provider, model, and input texts
     * @return response containing float[] vectors for each input
     */
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        // Reuse the router via a minimal proxy request
        LlmChatRequest proxy = LlmChatRequest.builder()
            .provider(request.provider())
            .model(request.model())
            .tenantId(request.tenantId())
            .userMessage("embed-routing-proxy")
            .build();
        ProviderResolution resolution = router.resolve(proxy);

        LlmEmbeddingRequest routed = new LlmEmbeddingRequest(
            resolution.resolvedProvider(),
            resolution.resolvedModel(),
            request.inputs(),
            request.tenantId()
        );
        log.debug("LLMate embed → {}", resolution.describe());
        return resolution.adapter().embed(routed);
    }

    // ── Async Convenience ─────────────────────────────────────

    /**
     * Async wrapper around {@link #chat(LlmChatRequest)}.
     * Runs on the common ForkJoinPool. For production use, supply a dedicated executor.
     */
    public CompletableFuture<LlmChatResponse> chatAsync(LlmChatRequest request) {
        return CompletableFuture.supplyAsync(() -> chat(request));
    }

    // ── Private Helpers ───────────────────────────────────────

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
