package com.llmate.model;

/**
 * Capabilities a provider adapter may support.
 * Used by the router to validate requests before dispatching.
 */
public enum LlmCapability {
    CHAT, // Standard chat completion
    STREAMING, // Token-by-token streaming
    EMBEDDINGS, // Text -> vector embeddings
    TOOL_CALLING, // Function/tool use
    VISION, // Image understanding in chat
    JSON_MODE, // Guaranteed JSON output
    IMAGE_GENERATION, // Text -> image (DALL-E, Stability)
    AUDIO_TRANSCRIPTION, // Audio -> text (Whisper)
    AUDIO_TTS, // Text -> audio (TTS)
    MODERATION, // Content safety moderation
    PASSTHROUGH, // Any OpenAI endpoint forwarded verbatim (openai-passthrough deployments)
    MULTIMODAL // Multi-type input (image+audio+text in chat)
}
