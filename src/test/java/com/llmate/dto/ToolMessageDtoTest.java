package com.llmate.dto;

import static org.assertj.core.api.Assertions.assertThat;

import tools.jackson.databind.json.JsonMapper;
import com.llmate.cache.CacheKeys;
import com.llmate.model.LlmChatRequest;
import java.util.List;
import org.junit.jupiter.api.Test;

/** OpenAI wire format: content parts, tool_calls, tool_call_id, tools, tool_choice. */
class ToolMessageDtoTest {
    private final JsonMapper om = JsonMapper.builder().build();

    @Test
    void contentPartsGiveTextAndImages() {
        var m = om.readValue("""
            {"role":"user","content":[{"type":"text","text":"what is"},{"type":"text","text":" this?"},
              {"type":"image_url","image_url":{"url":"http://x/y.png"}}]}""", ChatMessageDto.class).toModel();
        assertThat(m.getContent()).isEqualTo("what is this?");
        assertThat(m.getImages()).containsExactly("http://x/y.png");
    }

    @Test
    void toolCallsAndToolResultRoundTrip() {
        var a = om.readValue("""
            {"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function",
              "function":{"name":"w","arguments":"{\\"city\\":\\"Paris\\"}"}}]}""", ChatMessageDto.class).toModel();
        assertThat(a.getToolCalls()).hasSize(1);
        assertThat(a.getToolCalls().get(0).name()).isEqualTo("w");
        assertThat(a.getToolCalls().get(0).arguments()).isEqualTo("{\"city\":\"Paris\"}");
        var json = om.writeValueAsString(ChatMessageDto.from(a));
        assertThat(json).contains("\"tool_calls\"").contains("\"id\":\"c1\"");
        var t = om.readValue("{\"role\":\"tool\",\"tool_call_id\":\"c1\",\"content\":\"sunny\"}", ChatMessageDto.class).toModel();
        assertThat(t.getToolCallId()).isEqualTo("c1");
    }

    @Test
    void toolsAreKeptByRoutingCopyAndChangeTheCacheKey() {
        var tools = List.<java.util.Map<String, Object>>of(java.util.Map.of("type", "function"));
        var r = LlmChatRequest.builder().model("m").userMessage("hi").tools(tools).toolChoice("auto").build();
        var copy = r.withProviderAndModel("openai", "gpt");
        assertThat(copy.getTools()).isEqualTo(tools);
        assertThat(copy.getToolChoice()).isEqualTo("auto");
        var plain = LlmChatRequest.builder().model("m").userMessage("hi").build();
        assertThat(CacheKeys.chatKey(r, null)).isNotEqualTo(CacheKeys.chatKey(plain, null));
    }
}
