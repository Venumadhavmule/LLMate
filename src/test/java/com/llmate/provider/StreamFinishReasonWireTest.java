package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmStreamChunk;
import com.llmate.provider.ollama.OllamaProviderAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A native adapter's stream reports the provider's real finish reason (here Ollama {@code done_reason: length}). */
class StreamFinishReasonWireTest {

    @Test
    void ollamaStreamReportsLength() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String ndjson = "{\"model\":\"m\",\"created_at\":\"2024-01-01T00:00:00Z\",\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n"
                + "{\"model\":\"m\",\"created_at\":\"2024-01-01T00:00:00Z\",\"message\":{\"role\":\"assistant\",\"content\":\"lo\"},"
                + "\"done\":true,\"done_reason\":\"length\",\"prompt_eval_count\":3,\"eval_count\":2}\n";
        server.createContext("/api/chat", ex -> {
            byte[] b = ndjson.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            var d = new Deployment("d-1", "g", "ollama", "m", null, "http://127.0.0.1:" + server.getAddress().getPort(),
                    1, 1, 0, 0, 0, null, null, null);
            List<LlmStreamChunk> chunks = new OllamaProviderAdapter(d)
                    .chatStream(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build()).collectList().block();
            LlmStreamChunk last = chunks.get(chunks.size() - 1);
            assertThat(last.isFinished()).isTrue();
            assertThat(last.getFinishReason()).isEqualTo("length");
        } finally {
            server.stop(0);
        }
    }
}
