package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@code strict:true} on function tools reaches the upstream through the Spring AI OpenAI adapters. */
class StrictToolsWireTest {

    private static final String ANSWER = """
        {"id":"c1","object":"chat.completion","created":1,"model":"m","choices":[
          {"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}""";

    private static Map<String, Object> tool(String name, Boolean strict) {
        Map<String, Object> fn = new java.util.LinkedHashMap<>();
        fn.put("name", name);
        fn.put("parameters", Map.of("type", "object", "properties", Map.of("x", Map.of("type", "string")),
                "required", List.of("x"), "additionalProperties", false));
        if (strict != null) {
            fn.put("strict", strict);
        }
        return Map.of("type", "function", "function", fn);
    }

    @Test
    void strictIsSentOnlyWhenEveryToolAsksForIt() throws Exception {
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
            var adapter = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "m")
                    .apiKey("k").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort()).build());
            adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi"))
                    .tools(List.of(tool("a", true), tool("b", true))).build());
            assertThat(body.get()).contains("\"strict\":true").doesNotContain("\"strict\":false");

            adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi"))
                    .tools(List.of(tool("a", true), tool("b", null))).build());
            assertThat(body.get()).doesNotContain("\"strict\":true");
        } finally {
            srv.stop(0);
        }
    }
}
