package com.llmate.model;

/**
 * A single streaming token event emitted during a {@code chatStream()} call.
 * Collected as a {@code Flux<LlmStreamChunk>} and forwarded as Server-Sent Events.
 */
public record LlmStreamChunk(
        String id,
        String provider,
        String model,
        String deltaContent,   // The new token(s) in this chunk
        boolean finished,      // True only on the final chunk
        LlmUsage usage         // Populated only on the final chunk
) {
    public static LlmStreamChunk token(String id, String provider, String model, String delta) {
        return new LlmStreamChunk(id, provider, model, delta, false, null);
    }

    public static LlmStreamChunk done(String id, String provider, String model, LlmUsage usage) {
        return new LlmStreamChunk(id, provider, model, "", true, usage);
    }
}
