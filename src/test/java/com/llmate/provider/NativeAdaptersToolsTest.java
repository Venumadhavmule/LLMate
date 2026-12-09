package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import com.llmate.model.MessageRole;
import com.llmate.provider.anthropic.AnthropicProviderAdapter;
import com.llmate.provider.mistral.MistralProviderAdapter;
import com.llmate.provider.ollama.OllamaProviderAdapter;
import com.llmate.routing.Deployment;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** Anthropic, Mistral and Ollama prompts carry the tool definitions, tool calls and tool results. */
class NativeAdaptersToolsTest {

    private static LlmChatRequest request() {
        return LlmChatRequest.builder().model("m")
                .message(LlmMessage.user("weather?"))
                .message(new LlmMessage(MessageRole.ASSISTANT, "", List.of(new LlmToolCall("c0", "weather", "{}")), null, null))
                .message(new LlmMessage(MessageRole.TOOL, "sunny", null, "c0", null))
                .tools(List.of(Map.of("type", "function", "function", Map.of("name", "weather", "description", "d",
                        "parameters", Map.of("type", "object")))))
                .build();
    }

    private static void check(Object adapter) throws Exception {
        Method m = adapter.getClass().getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        Prompt p = (Prompt) m.invoke(adapter, request());
        var tools = ((ToolCallingChatOptions) p.getOptions()).getToolCallbacks();
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).getToolDefinition().name()).isEqualTo("weather");
        assertThat(p.getInstructions().get(1)).isInstanceOfSatisfying(AssistantMessage.class,
                a -> assertThat(a.getToolCalls()).hasSize(1));
        assertThat(p.getInstructions().get(2)).isInstanceOf(ToolResponseMessage.class);
    }

    @Test
    void anthropic() throws Exception {
        check(new AnthropicProviderAdapter(new Deployment("a", "g", "anthropic", "claude-x", "k", "http://localhost:1", 1)));
    }

    @Test
    void anthropicSendsHttpHeadersOption() throws Exception {
        var adapter = new AnthropicProviderAdapter(new Deployment("a", "g", "anthropic", "claude-x", "k", "http://localhost:1", 1));
        Method m = adapter.getClass().getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        var req = LlmChatRequest.builder().model("claude-x").userMessage("hi")
                .providerOptions(Map.of("http_headers", Map.of("x-session-affinity", "s1"))).build();
        var opts = (org.springframework.ai.anthropic.AnthropicChatOptions) ((Prompt) m.invoke(adapter, req)).getOptions();
        assertThat(opts.getHttpHeaders()).containsEntry("x-session-affinity", "s1");
    }

    @Test
    void mistral() throws Exception {
        check(new MistralProviderAdapter(new Deployment("a", "g", "mistral", "mistral-x", "k", "http://localhost:1", 1)));
    }

    @Test
    void ollama() throws Exception {
        check(new OllamaProviderAdapter(new Deployment("a", "g", "ollama", "llama", "k", "http://localhost:1", 1)));
    }

    private static Object choiceOf(Object adapter, Object toolChoice) throws Exception {
        Method m = adapter.getClass().getDeclaredMethod("buildPrompt", LlmChatRequest.class);
        m.setAccessible(true);
        LlmChatRequest r = request();
        r.setToolChoice(toolChoice);
        Prompt p = (Prompt) m.invoke(adapter, r);
        Method g = p.getOptions().getClass().getMethod("getToolChoice");
        return g.invoke(p.getOptions());
    }

    @Test
    void toolChoiceKindIsNormalised() {
        assertThat(OpenAiChatSupport.toolChoiceKind("AUTO")).isEqualTo("auto");
        assertThat(OpenAiChatSupport.toolChoiceKind("required")).isEqualTo("required");
        assertThat(OpenAiChatSupport.toolChoiceKind(Map.of("type", "function", "function", Map.of("name", "weather"))))
                .isEqualTo("function:weather");
        assertThat(OpenAiChatSupport.toolChoiceKind("bogus")).isNull();
        assertThat(OpenAiChatSupport.toolChoiceKind(null)).isNull();
    }

    @Test
    void toolChoiceReachesAnthropicAndMistral() throws Exception {
        var anthropic = new AnthropicProviderAdapter(new Deployment("a", "g", "anthropic", "claude-x", "k", "http://localhost:1", 1));
        assertThat(String.valueOf(choiceOf(anthropic, "required"))).containsIgnoringCase("any");
        assertThat(String.valueOf(choiceOf(anthropic, Map.of("type", "function", "function", Map.of("name", "weather")))))
                .contains("weather");
        assertThat(choiceOf(anthropic, null)).isNull();

        var mistral = new MistralProviderAdapter(new Deployment("a", "g", "mistral", "mistral-x", "k", "http://localhost:1", 1));
        assertThat(String.valueOf(choiceOf(mistral, "required"))).isEqualTo("ANY");
        assertThat(String.valueOf(choiceOf(mistral, "none"))).isEqualTo("NONE");
    }
}
