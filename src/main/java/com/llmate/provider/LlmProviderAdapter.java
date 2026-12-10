package com.llmate.provider;

import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmImageRequest;
import com.llmate.model.LlmImageResponse;
import com.llmate.model.LlmModerationRequest;
import com.llmate.model.LlmModerationResponse;
import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmTranscriptionRequest;
import com.llmate.model.LlmTranscriptionResponse;
import com.llmate.model.LlmTtsRequest;
import com.llmate.model.LlmTtsResponse;
import reactor.core.publisher.Flux;

import java.util.Set;

/**
 * The core extension point for LLMate providers.
 *
 * <p>
 * To add a new LLM provider:
 * <ol>
 * <li>Implement this interface</li>
 * <li>Annotate the class with {@code @Component}</li>
 * <li>Optionally gate it with {@code @ConditionalOnProperty}</li>
 * <li>Add a matching {@code llmate.providers.<id>.enabled=true} in
 * application.properties</li>
 * </ol>
 *
 * <p>
 * The {@link com.llmate.provider.ProviderRegistry} will auto-discover it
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
    default String displayName() {
        return providerId();
    }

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
     */
    default Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support streaming. " +
                        "Check capabilities() before calling chatStream().");
    }

    /**
     * Generate vector embeddings for the given input strings.
     */
    default LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support embeddings. " +
                        "Use a provider with LlmCapability.EMBEDDINGS.");
    }

    /**
     * Generate images from a text prompt (DALL-E, Stability, etc.).
     */
    default LlmImageResponse generateImage(LlmImageRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support image generation. " +
                        "Use a provider with LlmCapability.IMAGE_GENERATION.");
    }

    /**
     * Translate audio to English text (LiteLLM {@code audio_translation}, OpenAI {@code /audio/translations}).
     * Only the response formats and the prompt / temperature of the request apply; the language is not an input.
     */
    default com.llmate.model.LlmPassthroughResponse passthrough(com.llmate.model.LlmPassthroughRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not forward raw OpenAI endpoints (needs an openai-passthrough deployment).");
    }

    /** Audio translation, see below. */
    default LlmTranscriptionResponse translate(LlmTranscriptionRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support audio translation. " +
                        "Use a provider with LlmCapability.AUDIO_TRANSCRIPTION.");
    }

    /**
     * Transcribe audio to text (Whisper, Azure Speech, etc.).
     */
    default LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support audio transcription. " +
                        "Use a provider with LlmCapability.AUDIO_TRANSCRIPTION.");
    }

    /**
     * Convert text to speech audio.
     */
    default LlmTtsResponse textToSpeech(LlmTtsRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support text-to-speech. " +
                        "Use a provider with LlmCapability.AUDIO_TTS.");
    }

    /**
     * Moderate content for safety (hate, violence, self-harm, etc.).
     */
    default LlmModerationResponse moderate(LlmModerationRequest request) {
        throw new UnsupportedOperationException(
                "Provider '" + providerId() + "' does not support moderation. " +
                        "Use a provider with LlmCapability.MODERATION.");
    }

    /**
     * Health check — is the provider reachable and accepting requests?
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
