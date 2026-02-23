package com.llmate.model;

import java.time.Instant;
import java.util.List;

/**
 * Unified chat completion response — same structure regardless of which provider was used.
 */
public record LlmChatResponse(
        String id,
        String provider,
        String model,
        List<LlmChoice> choices,
        LlmUsage usage,
        Instant createdAt
) {
    /**
     * Convenience: returns the text content of the first choice.
     * This is what you want in 99% of cases.
     */
    public String firstContent() {
        if (choices == null || choices.isEmpty()) return "";
        LlmMessage msg = choices.get(0).message();
        return msg != null ? msg.content() : "";
    }

    public String finishReason() {
        if (choices == null || choices.isEmpty()) return null;
        return choices.get(0).finishReason();
    }
}
