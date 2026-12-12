package com.llmate.provider;

import com.llmate.model.LlmUsage;
import org.springframework.ai.chat.model.ChatResponse;

/** Token usage carried by a streamed Spring AI chunk (the final chunk when the provider reports it), else null. */
public final class StreamUsage {

    private StreamUsage() {
    }

    /** {@code providerOptions.stream_usage=false}: do not ask the provider for the usage chunk. */
    public static boolean disabled(com.llmate.model.LlmChatRequest req) {
        Object v = req == null || req.getProviderOptions() == null ? null : req.getProviderOptions().get("stream_usage");
        return Boolean.FALSE.equals(v) || (v instanceof String s && "false".equalsIgnoreCase(s.trim()));
    }

    public static LlmUsage of(ChatResponse chunk) {
        if (chunk == null || chunk.getMetadata() == null || chunk.getMetadata().getUsage() == null) {
            return null;
        }
        var u = chunk.getMetadata().getUsage();
        int p = u.getPromptTokens() != null ? u.getPromptTokens().intValue() : 0;
        int c = u.getCompletionTokens() != null ? u.getCompletionTokens().intValue() : 0;
        return p + c > 0 ? UsageDetails.apply(LlmUsage.of(p, c), u) : null;
    }
}
