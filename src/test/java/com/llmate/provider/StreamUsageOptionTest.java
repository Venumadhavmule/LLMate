package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.provider.groq.GroqProviderAdapter;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

/** The OpenAI-compatible adapters ask for the usage chunk of a stream. */
class StreamUsageOptionTest {

    @Test
    void openAiCompatiblePromptRequestsStreamUsage() throws Exception {
        var adapter = new GroqProviderAdapter("k", "http://localhost:1");
        Method m = com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter.class
                .getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        Prompt p = (Prompt) m.invoke(adapter, LlmChatRequest.builder().model("m").userMessage("hi").build());
        var opts = (OpenAiChatOptions) p.getOptions();
        assertThat(opts.getStreamOptions()).isNotNull();
        assertThat(opts.getStreamOptions().includeUsage()).isTrue();
    }

    @Test
    void streamUsageFalseOptionOmitsTheUsageRequest() throws Exception {
        var adapter = new GroqProviderAdapter("k", "http://localhost:1");
        Method m = com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter.class
                .getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        var req = LlmChatRequest.builder().model("m").userMessage("hi")
                .providerOptions(java.util.Map.of("stream_usage", false)).build();
        var opts = (OpenAiChatOptions) ((Prompt) m.invoke(adapter, req)).getOptions();
        assertThat(opts.getStreamOptions() == null || !Boolean.TRUE.equals(opts.getStreamOptions().includeUsage()))
                .isTrue();
    }
}
