package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.cache.CacheKeys;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.groq.GroqProviderAdapter;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

/** Typed top_p / stop / seed / user reach the adapter options, survive routing copies and change the cache key. */
class SamplingParamsTest {

    private static LlmChatRequest request() {
        return LlmChatRequest.builder().model("m").userMessage("hi").topP(0.5).stop(List.of("END")).seed(7).user("u1")
                .responseFormat("json_object").reasoningEffort("low").build();
    }

    @Test
    void openAiCompatibleAdapterSendsTheParameters() throws Exception {
        var adapter = new GroqProviderAdapter("k", "http://localhost:1");
        Method m = com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter.class
                .getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        var opts = (OpenAiChatOptions) ((Prompt) m.invoke(adapter, request())).getOptions();
        assertThat(opts.getTopP()).isEqualTo(0.5);
        assertThat(opts.getStop()).containsExactly("END");
        assertThat(opts.getSeed()).isEqualTo(7);
        assertThat(opts.getUser()).isEqualTo("u1");
            assertThat(opts.getReasoningEffort()).isEqualTo("low");
        assertThat(opts.getResponseFormat().getType())
                .isEqualTo(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT);
    }

    @Test
    void routingCopyKeepsThemAndTheCacheKeyDependsOnThem() {
        var copy = request().withProviderAndModel("openai", "gpt");
        assertThat(copy.getTopP()).isEqualTo(0.5);
        assertThat(copy.getStop()).containsExactly("END");
        assertThat(copy.getSeed()).isEqualTo(7);
        assertThat(copy.getUser()).isEqualTo("u1");
        assertThat(copy.getResponseFormat()).isEqualTo("json_object");
        assertThat(copy.getReasoningEffort()).isEqualTo("low");
        var plain = LlmChatRequest.builder().model("m").userMessage("hi").build();
        assertThat(CacheKeys.chatKey(request(), null)).isNotEqualTo(CacheKeys.chatKey(plain, null));
    }
}
