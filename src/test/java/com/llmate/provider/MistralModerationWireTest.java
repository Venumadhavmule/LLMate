package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmModerationRequest;
import com.llmate.provider.mistral.MistralProviderAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Mistral moderation: {@code POST /v1/moderations} with a bearer key, flags derived from the categories. */
class MistralModerationWireTest {

    @Test
    void moderationIsPostedAndMapped() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            path.set(ex.getRequestURI().getPath());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] out = ("{\"id\":\"x\",\"model\":\"mistral-moderation-latest\",\"results\":[{\"categories\":"
                    + "{\"violence_and_threats\":true,\"sexual\":false},\"category_scores\":"
                    + "{\"violence_and_threats\":0.9,\"sexual\":0.01}}]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new MistralProviderAdapter(Deployment.builder("d1", "g", "mistral", "mistral-moderation-latest")
                    .apiKey("k").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort()).build());
            var r = adapter.moderate(new LlmModerationRequest(null, null, "hello"));
            assertThat(path.get()).isEqualTo("/v1/moderations");
            assertThat(auth.get()).isEqualTo("Bearer k");
            assertThat(body.get()).contains("\"model\":\"mistral-moderation-latest\"").contains("\"hello\"");
            assertThat(r.isFlagged()).isTrue();
            assertThat(r.getCategories()).containsEntry("violence_and_threats", true).containsEntry("sexual", false);
            assertThat(r.getScores()).containsEntry("violence_and_threats", 0.9);
        } finally {
            srv.stop(0);
        }
    }
}
