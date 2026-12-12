package com.llmate.provider.openaiwire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmToolCall;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The {@code openai-passthrough} adapter against a fake OpenAI server ({@link HttpServer}). */
class OpenAiWireAdapterWireTest {

    /** A canned answer: status, extra headers, body. */
    record Reply(int status, Map<String, String> headers, String body) {
    }

    private HttpServer server;
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private volatile Reply next;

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
        paths.add(ex.getRequestURI().getPath());
        authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
        bodies.add(read(ex.getRequestBody()));
        Reply r = next;
        r.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", r.body().startsWith("data:") ? "text/event-stream" : "application/json");
        ex.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            ex.getResponseBody().write(out);
        }
        ex.close();
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        in.transferTo(buf);
        return buf.toString(StandardCharsets.UTF_8);
    }

    private OpenAiWireAdapter adapter() {
        var d = new Deployment("w-1", "g", "openai-passthrough", "gpt-4o-mini", "sk-test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", 1, 1, 0, 0, 0, null);
        return new OpenAiWireAdapter(d, Duration.ofSeconds(5));
    }

    private static LlmChatRequest chat() {
        return LlmChatRequest.builder().model("gpt-4o-mini").maxTokens(64).temperature(0.2)
                .message(LlmMessage.system("be brief"))
                .message(LlmMessage.user("weather?"))
                .message(assistantWithCall())
                .message(toolResult())
                .tools(List.of(Map.of("type", "function", "function", Map.of("name", "get_weather"))))
                .providerOptions(Map.of("frequency_penalty", 0.5, "unknown_field", "dropped"))
                .responseFormat("json_object")
                .build();
    }

    private static LlmMessage assistantWithCall() {
        LlmMessage m = LlmMessage.assistant("");
        m.setToolCalls(List.of(new LlmToolCall("call_1", "get_weather", "{\"city\":\"Paris\"}")));
        return m;
    }

    private static LlmMessage toolResult() {
        LlmMessage m = LlmMessage.user("sunny");
        m.setRole(com.llmate.model.MessageRole.TOOL);
        m.setToolCallId("call_1");
        return m;
    }

    @Test
    void chatSendsTheOpenAiBodyAndMapsTheAnswer() throws Exception {
        next = new Reply(200, Map.of(), """
                {"id":"chatcmpl-1","model":"gpt-4o-mini-2024","choices":[{"index":0,
                 "message":{"role":"assistant","content":"sunny","refusal":null},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":11,"completion_tokens":3,"total_tokens":14,
                   "prompt_tokens_details":{"cached_tokens":4},"completion_tokens_details":{"reasoning_tokens":1}}}
                """);
        var r = adapter().chat(chat());

        assertThat(paths).containsExactly("/v1/chat/completions");
        assertThat(authHeaders).containsExactly("Bearer sk-test");
        String sent = bodies.get(0);
        assertThat(sent).contains("\"max_tokens\":64", "\"response_format\":{\"type\":\"json_object\"}",
                "\"frequency_penalty\":0.5", "\"tool_call_id\":\"call_1\"", "\"tool_calls\"", "get_weather")
                .doesNotContain("unknown_field", "\"stream\"");

        assertThat(r.firstContent()).isEqualTo("sunny");
        assertThat(r.getId()).isEqualTo("chatcmpl-1");
        assertThat(r.getProvider()).isEqualTo("w-1");
        assertThat(r.getUsage().getPromptTokens()).isEqualTo(11);
        assertThat(r.getUsage().getCachedTokens()).isEqualTo(4);
        assertThat(r.getUsage().getReasoningTokens()).isEqualTo(1);
        assertThat(r.finishReason()).isEqualTo("stop");
    }

    @Test
    void toolCallsOfTheAnswerAreMapped() throws Exception {
        next = new Reply(200, Map.of(), """
                {"id":"c","model":"m","choices":[{"index":0,"message":{"role":"assistant","content":null,
                 "tool_calls":[{"id":"call_9","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
                 "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """);
        var choice = adapter().chat(chat()).getChoices().get(0);
        assertThat(choice.getFinishReason()).isEqualTo("tool_calls");
        assertThat(choice.getMessage().getToolCalls()).containsExactly(new LlmToolCall("call_9", "get_weather", "{}"));
    }

    @Test
    void rateLimitCarriesRetryAfter() {
        next = new Reply(429, Map.of("Retry-After", "3"), "{\"error\":{\"message\":\"slow down\"}}");
        assertThatThrownBy(() -> adapter().chat(chat()))
                .isInstanceOfSatisfying(LlmRateLimitException.class, e -> {
                    assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(3));
                    assertThat(e.getMessage()).contains("slow down");
                });
    }

    @Test
    void clientErrorIsNotRetryableServerErrorIs() {
        next = new Reply(400, Map.of(), "{\"error\":{\"message\":\"bad param\",\"param\":\"n\"}}");
        assertThatThrownBy(() -> adapter().chat(chat()))
                .isInstanceOfSatisfying(LlmProviderException.class, e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(400);
                    assertThat(e.isRetryable()).isFalse();
                });
        next = new Reply(500, Map.of(), "boom");
        assertThatThrownBy(() -> adapter().chat(chat()))
                .isInstanceOfSatisfying(LlmProviderException.class, e -> assertThat(e.isRetryable()).isTrue());
    }

    @Test
    void streamJoinsDeltasAndKeepsTheUsageFrame() throws Exception {
        next = new Reply(200, Map.of(), String.join("\n",
                "data: {\"id\":\"s1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"}}]}",
                "",
                "data: {\"id\":\"s1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"},\"finish_reason\":\"stop\"}]}",
                "",
                "data: {\"id\":\"s1\",\"model\":\"m\",\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}",
                "",
                "data: [DONE]",
                ""));
        var chunks = adapter().chatStream(chat()).collectList().block(Duration.ofSeconds(10));

        assertThat(bodies.get(0)).contains("\"stream\":true", "\"include_usage\":true");
        assertThat(chunks).hasSize(3);
        assertThat(chunks.stream().map(c -> c.getDeltaContent()).collect(java.util.stream.Collectors.joining()))
                .isEqualTo("Hello");
        assertThat(chunks.get(1).isFinished()).isTrue();
        assertThat(chunks.get(1).getFinishReason()).isEqualTo("stop");
        assertThat(chunks.get(2).getUsage().getTotalTokens()).isEqualTo(7);
    }

    @Test
    void streamWithoutUsageRequestAsksForNoUsageFrame() throws Exception {
        next = new Reply(200, Map.of(), "data: [DONE]\n");
        var chunks = adapter().chatStream(LlmChatRequest.builder().model("m").providerOptions(Map.of("stream_usage", false))
                .message(LlmMessage.user("hi")).build()).collectList().block(Duration.ofSeconds(10));
        assertThat(chunks).isEmpty();
        assertThat(bodies.get(0)).doesNotContain("stream_options");
    }

    @Test
    void streamErrorIsRaisedAsTheCallError() {
        next = new Reply(429, Map.of("Retry-After", "1"), "{\"error\":{\"message\":\"no\"}}");
        assertThatThrownBy(() -> adapter().chatStream(chat()).collectList().block(Duration.ofSeconds(10)))
                .isInstanceOf(LlmRateLimitException.class);
    }

    @Test
    void embeddingsSendInputAndReadVectors() throws Exception {
        next = new Reply(200, Map.of(), """
                {"object":"list","model":"text-embedding-3-small","data":[
                  {"object":"embedding","index":0,"embedding":[0.5,-1.0]},
                  {"object":"embedding","index":1,"embedding":[2.0,3.0]}],
                 "usage":{"prompt_tokens":4,"total_tokens":4}}
                """);
        var r = adapter().embed(LlmEmbeddingRequest.of("w-1", "text-embedding-3-small", List.of("a", "b")));

        assertThat(paths).containsExactly("/v1/embeddings");
        assertThat(bodies.get(0)).contains("\"input\":[\"a\",\"b\"]", "\"encoding_format\":\"float\"");
        assertThat(r.getEmbeddings()).hasSize(2);
        assertThat(r.getEmbeddings().get(0)).containsExactly(0.5f, -1.0f);
        assertThat(r.getUsage().getPromptTokens()).isEqualTo(4);
    }
}
