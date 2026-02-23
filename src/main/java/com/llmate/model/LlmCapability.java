package com.llmate.model;

/**
 * Capabilities a provider adapter may support.
 * Used by the router to validate requests before dispatching.
 */
public enum LlmCapability {
    CHAT,           // Standard chat completion
    STREAMING,      // Token-by-token streaming
    EMBEDDINGS,     // Text → vector embeddings
    TOOL_CALLING,   // Function/tool use
    VISION,         // Image understanding
    JSON_MODE       // Guaranteed JSON output
}
