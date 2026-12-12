package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@code n} > 1 is sent upstream and every returned choice comes back with its own index and finish reason. */
class ChatNChoicesWireTest {

    private static final String ANSWER = """
        {"id":"c1","object":"chat.completion","created":1,"model":"m","choices":[
          {"index":0,"message":{"role":"assistant","content":"one"},"finish_reason":"stop"},
          {"index":1,"message":{"role":"assistant","content":"two"},"finish_reason":"length"}],
         "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}""";

    @Test
    void nChoicesAreSentAndReturned() throws Exception {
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
            var r = adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi"))
                    .providerOptions(Map.of("n", 2, "frequency_penalty", 0.5, "logit_bias", Map.of("50256", -100), "logprobs", true, "top_logprobs", 2)).build());
            assertThat(body.get()).contains("\"n\":2").contains("\"frequency_penalty\":0.5").contains("\"50256\":-100")
                    .contains("\"logprobs\":true").contains("\"top_logprobs\":2");
            assertThat(r.getChoices()).hasSize(2);
            assertThat(r.getChoices().get(1).getIndex()).isEqualTo(1);
            assertThat(r.getChoices().get(1).getMessage().getContent()).isEqualTo("two");
            assertThat(r.getChoices().get(1).getFinishReason()).isEqualTo("length");
            assertThat(r.getUsage().getCompletionTokens()).isEqualTo(4);
        } finally {
            srv.stop(0);
        }
    }
}
