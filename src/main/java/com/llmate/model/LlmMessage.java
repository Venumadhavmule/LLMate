package com.llmate.model;

import java.util.Objects;

/**
 * A single message in an LLM conversation (role + content).
 */
public record LlmMessage(MessageRole role, String content) {

    public LlmMessage {
        Objects.requireNonNull(role,    "role must not be null");
        Objects.requireNonNull(content, "content must not be null");
    }

    // ── Static factory helpers ────────────────────────────────
    public static LlmMessage system(String content)    { return new LlmMessage(MessageRole.SYSTEM,    content); }
    public static LlmMessage user(String content)      { return new LlmMessage(MessageRole.USER,      content); }
    public static LlmMessage assistant(String content) { return new LlmMessage(MessageRole.ASSISTANT, content); }
}
