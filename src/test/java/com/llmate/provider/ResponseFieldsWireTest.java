package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmMessage;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** {@code message.refusal} of an OpenAI answer reaches the LLMate message; null when the model did not refuse. */
class ResponseFieldsWireTest {

    private static final String REFUSED = """
        {"id":"c1","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,"message":{"role":"assistant","content":null,"refusal":"I can't help with that."},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}""";

    private static final String PLAIN = """
        {"id":"c2","object":"chat.completion","created":1,"model":"m",
         "choices":[{"index":0,"message":{"role":"assistant","content":"hi","refusal":null},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}""";

    private static LlmChatResponse call(String answer) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "m")
                    .apiKey("k").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort()).build());
            return adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void refusalIsReturned() throws Exception {
        LlmChatResponse r = call(REFUSED);
        assertThat(r.getChoices().get(0).getMessage().getRefusal()).isEqualTo("I can't help with that.");
    }

    @Test
    void refusalAbsentWhenNotSent() throws Exception {
        LlmChatResponse r = call(PLAIN);
        assertThat(r.getChoices().get(0).getMessage().getRefusal()).isNull();
        assertThat(r.getChoices().get(0).getMessage().getContent()).isEqualTo("hi");
    }
}
