package com.llmate.provider.openaiwire;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Raw chat completions (plan slice B): the caller's body goes to the wire deployment and the upstream body comes back. */
class OpenAiWireRawChatTest {

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private volatile String reply;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] out = reply.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", reply.startsWith("data:") ? "text/event-stream" : "application/json");
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    private OpenAiWireAdapter adapter() {
        var d = new Deployment("w-1", "g", "openai-passthrough", "gpt-4o-mini", "sk-test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", 1, 1, 0, 0, 0, null);
        return new OpenAiWireAdapter(d, Duration.ofSeconds(5));
    }

    private static LlmChatRequest raw(Map<String, Object> body) {
        LlmChatRequest r = LlmChatRequest.builder().model("gpt-4o-mini").message(LlmMessage.user("hi")).build();
        r.setWireBody(new LinkedHashMap<>(body));
        r.setWireMessagesSnapshot(String.valueOf(r.getMessages()));
        return r;
    }

    @Test
    void unknownFieldsGoUpAndTheUpstreamBodyComesBackVerbatim() throws Exception {
        reply = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"gpt-4o-mini\",\"system_fingerprint\":\"fp_1\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"yo\"},\"finish_reason\":\"stop\","
                + "\"logprobs\":{\"content\":[{\"token\":\"yo\",\"logprob\":-0.1}]}}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", "group-name");
        body.put("messages", List.of(Map.of("role", "user", "content", "hi")));
        body.put("foo_future", 1);
        body.put("logprobs", true);
        body.put("x_llmate", Map.of("routing", "x"));

        var r = adapter().chat(raw(body));

        assertThat(bodies.get(0)).contains("\"foo_future\":1", "\"logprobs\":true", "\"model\":\"gpt-4o-mini\"")
                .doesNotContain("x_llmate", "group-name");
        assertThat(r.getWireBody()).containsEntry("system_fingerprint", "fp_1");
        assertThat(r.getWireBody().toString()).contains("logprobs", "-0.1");
        assertThat(r.getUsage().getTotalTokens()).isEqualTo(4);
        assertThat(r.firstContent()).isEqualTo("yo");
    }

    @Test
    void messagesChangedByAFilterAreReserialized() throws Exception {
        reply = "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                + "\"finish_reason\":\"stop\"}]}";
        LlmChatRequest req = raw(Map.of("model", "g", "messages", List.of(Map.of("role", "user", "content", "hi"))));
        req.setMessages(List.of(LlmMessage.system("injected by memory"), LlmMessage.user("hi")));

        adapter().chat(req);

        assertThat(bodies.get(0)).contains("injected by memory");
    }

    @Test
    void requestWithoutWireBodyIsStillMappedAndHasNoWireBodyBack() throws Exception {
        reply = "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                + "\"finish_reason\":\"stop\"}]}";
        var r = adapter().chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
        assertThat(r.getWireBody()).isNull();
    }

    @Test
    void streamFramesCarryTheirRawData() throws Exception {
        String f1 = "{\"id\":\"s1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"},\"obfuscation\":\"zz\"}]}";
        reply = "data: " + f1 + "\n\ndata: [DONE]\n";
        var chunks = adapter().chatStream(raw(Map.of("model", "g", "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "hi"))))).collectList().block(Duration.ofSeconds(10));
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).getWireData()).isEqualTo(f1);
        assertThat(bodies.get(0)).contains("\"include_usage\":true");
    }
}
