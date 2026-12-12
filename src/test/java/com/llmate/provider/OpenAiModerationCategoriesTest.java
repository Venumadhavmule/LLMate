package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmModerationRequest;
import com.llmate.provider.openai.OpenAiProviderAdapter;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiModerationModel;
import org.springframework.ai.openai.OpenAiModerationOptions;

/** The moderation result keeps OpenAI's category names (slash / dash) and scores. */
class OpenAiModerationCategoriesTest {

    @Test
    void categoriesAndScoresAreReturnedWithOpenAiNames() throws Exception {
        String[] names = {"sexual", "hate", "harassment", "self-harm", "sexual/minors", "hate/threatening",
                "violence/graphic", "self-harm/intent", "self-harm/instructions", "harassment/threatening", "violence"};
        StringBuilder cats = new StringBuilder();
        StringBuilder sc = new StringBuilder();
        for (String n : names) {
            boolean on = n.equals("hate/threatening") || n.equals("violence");
            cats.append(cats.length() > 0 ? "," : "").append('"').append(n).append("\":").append(on);
            sc.append(sc.length() > 0 ? "," : "").append('"').append(n).append("\":")
                    .append(n.equals("hate/threatening") ? "0.9" : on ? "0.7" : "0.01");
        }
        String json = "{\"id\":\"modr-1\",\"model\":\"omni-moderation-latest\",\"results\":[{\"flagged\":true,"
                + "\"categories\":{" + cats + "},\"category_scores\":{" + sc + "}}]}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            var model = OpenAiModerationModel.builder().options(OpenAiModerationOptions.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).apiKey("k").build()).build();
            var adapter = new OpenAiProviderAdapter((OpenAiChatModel) null, (OpenAiEmbeddingModel) null,
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(model));
            var r = adapter.moderate(new LlmModerationRequest(null, "omni-moderation-latest", "x"));
            assertThat(r.isFlagged()).isTrue();
            assertThat(r.getCategories()).containsEntry("hate/threatening", true).containsEntry("hate", false)
                    .containsEntry("violence", true).containsKey("self-harm/intent");
            assertThat(r.getScores().get("hate/threatening")).isEqualTo(0.9);
        } finally {
            server.stop(0);
        }
    }
}
