package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmModerationRequest;
import com.llmate.provider.openai.OpenAiProviderAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Deployments moderate text and multimodal parts through {@code POST {base-url}/moderations}. */
class OpenAiImageModerationWireTest {

    @Test
    void imagePartsAreForwardedAndFlagsMapped() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            path.set(ex.getRequestURI().getPath());
            byte[] out = ("{\"id\":\"modr-1\",\"model\":\"omni-moderation-latest\",\"results\":[{\"flagged\":true,"
                    + "\"categories\":{\"violence\":true,\"sexual\":false},\"category_scores\":{\"violence\":0.8,\"sexual\":0.0},"
                    + "\"category_applied_input_types\":{\"violence\":[\"text\",\"image\"],\"sexual\":[\"image\"]}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new OpenAiProviderAdapter(Deployment.builder("d1", "g", "openai", "omni-moderation-latest")
                    .apiKey("k").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/v1").build());
            var parts = List.<Map<String, Object>>of(Map.of("type", "text", "text", "hi"),
                    Map.of("type", "image_url", "image_url", Map.of("url", "https://x/y.png")));
            var r = adapter.moderate(new LlmModerationRequest(null, "omni-moderation-latest", null, parts));
            assertThat(path.get()).isEqualTo("/v1/moderations");
            assertThat(body.get()).contains("\"image_url\"").contains("https://x/y.png");
            assertThat(r.isFlagged()).isTrue();
            assertThat(r.getCategories()).containsEntry("violence", true);
            assertThat(r.getScores()).containsEntry("violence", 0.8);
            assertThat(r.getAppliedInputTypes()).containsEntry("violence", List.of("text", "image"))
                    .containsEntry("sexual", List.of("image"));
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void globalAdapterModeratesImagesThroughItsBaseUrl() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            path.set(ex.getRequestURI().getPath());
            byte[] out = ("{\"id\":\"modr-1\",\"model\":\"omni-moderation-latest\",\"results\":[{\"flagged\":true,"
                    + "\"categories\":{\"violence\":true,\"sexual\":false},\"category_scores\":{\"violence\":0.8,\"sexual\":0.0}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new OpenAiProviderAdapter(null, null, java.util.Optional.empty(), java.util.Optional.empty(),
                    java.util.Optional.empty(), java.util.Optional.empty(), "http://127.0.0.1:" + srv.getAddress().getPort(), "k");
            var parts = List.<Map<String, Object>>of(Map.of("type", "text", "text", "hi"),
                    Map.of("type", "image_url", "image_url", Map.of("url", "https://x/y.png")));
            var r = adapter.moderate(new LlmModerationRequest(null, "omni-moderation-latest", null, parts));
            assertThat(path.get()).isEqualTo("/v1/moderations");
            assertThat(body.get()).contains("\"image_url\"").contains("https://x/y.png");
            assertThat(r.isFlagged()).isTrue();
            assertThat(r.getCategories()).containsEntry("violence", true);
            assertThat(r.getScores()).containsEntry("violence", 0.8);
        } finally {
            srv.stop(0);
        }
    }
}
