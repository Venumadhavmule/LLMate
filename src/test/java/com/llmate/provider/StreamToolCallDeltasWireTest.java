package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmToolCall;
import com.llmate.provider.groq.GroqProviderAdapter;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A streamed tool call split over several SSE deltas reaches the client as one complete call. */
class StreamToolCallDeltasWireTest {

    private static String sse(String delta, String finish) {
        return "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":"
                + delta + ",\"finish_reason\":" + finish + "}]}\n\n";
    }

    @Test
    void partialArgumentsAreMergedIntoOneCall() throws Exception {
        String body = sse("{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"weather\",\"arguments\":\"\"}}]}", "null")
                + sse("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\":\"}}]}", "null")
                + sse("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Paris\\\"}\"}}]}", "null")
                + sse("{}", "\"tool_calls\"") + "data: [DONE]\n\n";
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new GroqProviderAdapter("k", "http://127.0.0.1:" + srv.getAddress().getPort());
            List<LlmStreamChunk> chunks = adapter.chatStream(LlmChatRequest.builder().model("m").userMessage("w?").build())
                    .collectList().block(java.time.Duration.ofSeconds(10));
            List<LlmToolCall> calls = chunks.stream().filter(c -> c.getToolCalls() != null)
                    .flatMap(c -> c.getToolCalls().stream()).toList();
            assertThat(calls).containsExactly(new LlmToolCall("call_1", "weather", "{\"city\":\"Paris\"}"));
        } finally {
            srv.stop(0);
        }
    }
}
