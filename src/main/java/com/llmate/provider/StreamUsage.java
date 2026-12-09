package com.llmate.provider;

import com.llmate.model.LlmUsage;
import org.springframework.ai.chat.model.ChatResponse;

/** Token usage carried by a streamed Spring AI chunk (the final chunk when the provider reports it), else null. */
public final class StreamUsage {

    private StreamUsage() {
    }

    public static LlmUsage of(ChatResponse chunk) {
        if (chunk == null || chunk.getMetadata() == null || chunk.getMetadata().getUsage() == null) {
            return null;
        }
        var u = chunk.getMetadata().getUsage();
        int p = u.getPromptTokens() != null ? u.getPromptTokens().intValue() : 0;
        int c = u.getCompletionTokens() != null ? u.getCompletionTokens().intValue() : 0;
        return p + c > 0 ? LlmUsage.of(p, c) : null;
    }
}
