package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import com.llmate.model.MessageRole;
import com.llmate.provider.groq.GroqProviderAdapter;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Tools, tool results and images go out in the OpenAI format; tool calls of the answer come back, unexecuted. */
class ToolCallingWireTest {

    private static final String ANSWER = """
        {"id":"x","object":"chat.completion","model":"m","choices":[{"index":0,"finish_reason":"tool_calls",
         "message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
           "function":{"name":"weather","arguments":"{\\"city\\":\\"Paris\\"}"}}]}}],
         "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}""";

    @Test
    void toolsAreSentAndToolCallsReturned() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ANSWER.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new GroqProviderAdapter("k", "http://127.0.0.1:" + srv.getAddress().getPort());
            var req = LlmChatRequest.builder().model("m")
                    .message(LlmMessage.user("weather?"))
                    .message(new LlmMessage(MessageRole.ASSISTANT, "", List.of(new LlmToolCall("c0", "weather", "{}")), null, null))
                    .message(new LlmMessage(MessageRole.TOOL, "sunny", null, "c0", null))
                    .message(new LlmMessage(MessageRole.USER, "and here?", null, null, List.of("http://x/y.png")))
                    .tools(List.of(Map.of("type", "function", "function", Map.of("name", "weather", "description", "d",
                            "parameters", Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")))))))
                    .toolChoice("auto").build();
            var resp = adapter.chat(req);
            var msg = resp.getChoices().get(0).getMessage();
            assertThat(msg.getToolCalls()).containsExactly(new LlmToolCall("call_1", "weather", "{\"city\":\"Paris\"}"));
            assertThat(resp.getChoices().get(0).getFinishReason()).isEqualTo("tool_calls");
            String sent = body.get();
            assertThat(sent).contains("\"tools\"").contains("\"name\":\"weather\"").contains("\"tool_choice\"")
                    .contains("\"tool_call_id\":\"c0\"").contains("image_url").contains("http://x/y.png");
        } finally {
            srv.stop(0);
        }
    }
}
