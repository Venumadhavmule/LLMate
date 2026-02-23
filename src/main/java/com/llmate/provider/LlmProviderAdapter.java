package com.llmate.provider;

import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmStreamChunk;
import reactor.core.publisher.Flux;

import java.util.Set;

/**
 * The core extension point for LLMate providers.
 *
 * <p>To add a new LLM provider:
 * <ol>
 *   <li>Implement this interface</li>
 *   <li>Annotate the class with {@code @Component}</li>
 *   <li>Optionally gate it with {@code @ConditionalOnProperty}</li>
 *   <li>Add a matching {@code llmate.providers.<id>.enabled=true} in application.properties</li>
 * </ol>
 *
 * <p>The {@link com.llmate.provider.ProviderRegistry} will auto-discover it
 * via Spring's dependency injection — no further registration needed.
 */
public interface LlmProviderAdapter {

    /**
     * Unique, lowercase provider identifier.
     * Matches the {@code provider} field in {@link LlmChatRequest}.
     * Convention: "openai", "anthropic", "ollama", "vertexai", "azureopenai"
     */
    String providerId();

    /** Human-readable name shown in /api/v1/providers */
    default String displayName() { return providerId(); }

    /**
     * Capabilities this adapter supports.
     * The router uses this to validate requests before dispatch.
     */
    Set<LlmCapability> capabilities();

    /**
     * Synchronous (blocking) chat completion.
     * Uses virtual threads — safe to call from any thread.
     */
    LlmChatResponse chat(LlmChatRequest request);

    /**
     * Reactive streaming chat. Returns a cold {@code Flux} of token chunks.
     *
     * Default implementation throws {@code UnsupportedOperationException}.
     * Override to support streaming.
     */
    default Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        throw new UnsupportedOperationException(
            "Provider '" + providerId() + "' does not support streaming. " +
            "Check capabilities() before calling chatStream().");
    }

    /**
     * Generate vector embeddings for the given input strings.
     *
     * Default implementation throws {@code UnsupportedOperationException}.
     * Override to support embeddings.
     */
    default LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        throw new UnsupportedOperationException(
            "Provider '" + providerId() + "' does not support embeddings. " +
            "Use a provider with LlmCapability.EMBEDDINGS.");
    }

    /**
     * Health check — is the provider reachable and accepting requests?
     * Used by the Actuator health indicator and the fallback router.
     */
    default boolean isAvailable() {
        return true;
    }

    /**
     * Whether this adapter supports a specific capability.
     */
    default boolean supports(LlmCapability capability) {
        return capabilities().contains(capability);
    }
}
