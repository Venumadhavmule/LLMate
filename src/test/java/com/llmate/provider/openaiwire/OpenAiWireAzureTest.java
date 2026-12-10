package com.llmate.provider.openaiwire;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmPassthroughRequest;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code azure-openai-passthrough}: Azure URL layout, {@code api-version}, {@code api-key} / Entra bearer. */
class OpenAiWireAzureTest {

    private HttpServer server;
    private final AtomicReference<String> seen = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.set(ex.getRequestMethod() + " " + ex.getRequestURI() + " api-key=" + ex.getRequestHeaders().getFirst("api-key")
                    + " auth=" + ex.getRequestHeaders().getFirst("Authorization"));
            ex.getRequestBody().readAllBytes();
            byte[] out = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private OpenAiWireAdapter adapter(Map<String, String> options) {
        var d = new Deployment("az-1", "g", "azure-openai-passthrough", "my-gpt4o", "az-key",
                "http://127.0.0.1:" + server.getAddress().getPort(), 1, 1, 0, 0, 0, null, null, options);
        return new OpenAiWireAdapter(d, Duration.ofSeconds(5), true);
    }

    @Test
    void chatGoesToTheDeploymentPathWithApiVersionAndApiKey() {
        adapter(Map.of(Deployment.API_VERSION, "2024-06-01"))
                .chat(LlmChatRequest.builder().model("my-gpt4o").message(LlmMessage.user("hi")).build());
        assertThat(seen.get()).isEqualTo("POST /openai/deployments/my-gpt4o/chat/completions?api-version=2024-06-01 api-key=az-key auth=null");
    }

    @Test
    void entraTokenIsSentAsBearerInsteadOfTheApiKey() {
        adapter(Map.of(Deployment.AZURE_AD_TOKEN, "tok-1"))
                .chat(LlmChatRequest.builder().model("my-gpt4o").message(LlmMessage.user("hi")).build());
        assertThat(seen.get()).endsWith("api-key=null auth=Bearer tok-1").contains("api-version=2024-10-21");
    }

    @Test
    void otherEndpointsUseTheOpenaiPrefixAndKeepTheQuery() {
        adapter(Map.of(Deployment.API_VERSION, "2024-06-01")).passthrough(
                new LlmPassthroughRequest("GET", "/files", "purpose=batch", null, new byte[0], null));
        assertThat(seen.get()).startsWith("GET /openai/files?purpose=batch&api-version=2024-06-01 ");
    }
}
