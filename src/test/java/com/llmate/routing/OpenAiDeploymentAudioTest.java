package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.gateway.LlmGateway;
import com.llmate.memory.LlmChatMemoryService;
import com.llmate.model.LlmModerationRequest;
import com.llmate.model.LlmTranscriptionRequest;
import com.llmate.provider.ProviderRegistry;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

/** {@code openai} model-list deployments transcribe, translate and moderate over their own base URL (LiteLLM api_base). */
class OpenAiDeploymentAudioTest {

    @Test
    void deploymentServesTranscriptionTranslationAndModeration() throws Exception {
        Map<String, String> bodies = new ConcurrentHashMap<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            bodies.put(path, new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                    + "|auth=" + ex.getRequestHeaders().getFirst("Authorization"));
            String out = switch (path) {
                case "/v1/audio/transcriptions" -> "{\"task\":\"transcribe\",\"language\":\"french\",\"duration\":3.5,"
                        + "\"text\":\"bonjour\",\"segments\":[{\"id\":0,\"start\":0.0,\"end\":3.5,\"text\":\"bonjour\"}]}";
                case "/v1/audio/translations" -> "{\"text\":\"hello\"}";
                default -> "{\"model\":\"omni-moderation-latest\",\"results\":[{\"flagged\":false,"
                        + "\"categories\":{\"violence\":false},\"category_scores\":{\"violence\":0.01}}]}";
            };
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.start();
        try {
            var props = new LlmateProperties();
            for (String[] g : List.of(new String[] {"stt", "whisper-1"}, new String[] {"mod", "omni-moderation-latest"})) {
                var e = new LlmateProperties.ModelEntry();
                e.setName(g[0]);
                e.setProvider("openai");
                e.setModel(g[1]);
                e.setApiKey("dep-key");
                e.setBaseUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/v1");
                props.getModelList().add(e);
            }
            var providers = new ProviderRegistry(List.of());
            var deployments = new DeploymentRegistry(props, providers,
                    List.of(new com.llmate.provider.openai.OpenAiProviderAdapter.Factory()), () -> 0.0);
            var gateway = new LlmGateway(new LlmRouter(providers, props, deployments), providers, List.of(),
                    new LlmChatMemoryService(), props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
            var audio = new ByteArrayResource(new byte[] {1, 2, 3}) {
                @Override
                public String getFilename() {
                    return "a.mp3";
                }
            };

            var t = gateway.transcribeWithMeta(new LlmTranscriptionRequest(null, "stt", audio, "fr", null, "json", null),
                    null, null, Set.of()).value();
            assertThat(t.getText()).isEqualTo("bonjour");
            assertThat(t.getDuration()).isEqualTo(3.5);
            assertThat(t.getLanguage()).isEqualTo("french");
            assertThat(t.getSegments()).hasSize(1);
            String sent = bodies.get("/v1/audio/transcriptions");
            assertThat(sent).contains("name=\"model\"\r\n\r\nwhisper-1").contains("name=\"language\"\r\n\r\nfr")
                    .contains("verbose_json").endsWith("auth=Bearer dep-key");

            var tr = gateway.translateWithMeta(new LlmTranscriptionRequest(null, "stt", audio, null, null, "json", null),
                    null, null, Set.of()).value();
            assertThat(tr.getText()).isEqualTo("hello");
            assertThat(bodies.get("/v1/audio/translations")).doesNotContain("name=\"language\"");

            var m = gateway.moderateWithMeta(new LlmModerationRequest(null, "mod", "hi")).value();
            assertThat(m.isFlagged()).isFalse();
            assertThat(m.getScores()).containsEntry("violence", 0.01);
        } finally {
            srv.stop(0);
        }
    }
}
