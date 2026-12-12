package com.llmate.provider.openaiwire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmException;
import com.llmate.model.LlmPassthroughRequest;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code passthrough}: method, path, query, content type and bytes go up; status, type and bytes come back. */
class OpenAiWirePassthroughTest {

    private HttpServer server;
    private final AtomicReference<String> seen = new AtomicReference<>();
    private volatile int status = 200;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.set(ex.getRequestMethod() + " " + ex.getRequestURI() + " auth=" + ex.getRequestHeaders().getFirst("Authorization")
                    + " ct=" + ex.getRequestHeaders().getFirst("Content-Type") + " body="
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = (status == 200 ? "{\"data\":[]}" : "{\"error\":{\"message\":\"nope\"}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private OpenAiWireAdapter adapter() {
        var d = new Deployment("w-1", "g", "openai-passthrough", "gpt-4o-mini", "sk-test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", 1, 1, 0, 0, 0, null);
        return new OpenAiWireAdapter(d, Duration.ofSeconds(5));
    }

    @Test
    void forwardsMethodPathQueryAndBody() {
        var r = adapter().passthrough(new LlmPassthroughRequest("DELETE", "/files/file-1", "purpose=x", "application/json",
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8), null));
        assertThat(seen.get()).isEqualTo("DELETE /v1/files/file-1?purpose=x auth=Bearer sk-test ct=application/json body={\"a\":1}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo("{\"data\":[]}");
    }

    @Test
    void upstreamErrorIsRaisedWithItsBody() {
        status = 404;
        assertThatThrownBy(() -> adapter().passthrough(new LlmPassthroughRequest("GET", "/files/x", null, null, new byte[0], null)))
                .isInstanceOfSatisfying(LlmException.class, e -> {
                    assertThat(e.upstreamStatus()).isEqualTo(404);
                    assertThat(e.upstreamBody()).contains("nope");
                });
    }

    @Test
    void rawEmbeddingsKeepBase64AndUnknownFieldsBothWays() {
        status = 200;
        server.removeContext("/");
        server.createContext("/", ex -> {
            seen.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ("{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":\"AAAAPw==\"}],"
                    + "\"model\":\"te3\",\"usage\":{\"prompt_tokens\":2,\"total_tokens\":2},\"foo\":1}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        var wire = new java.util.LinkedHashMap<String, Object>();
        wire.put("model", "group");
        wire.put("input", "hi");
        wire.put("encoding_format", "base64");
        wire.put("x_llmate", java.util.Map.of());
        wire.put("future_field", true);
        var req = new com.llmate.model.LlmEmbeddingRequest(null, "te3", java.util.List.of("hi"), null, null, null, null, wire);

        var r = adapter().embed(req);

        assertThat(seen.get()).contains("\"encoding_format\":\"base64\"", "\"future_field\":true", "\"model\":\"te3\"")
                .doesNotContain("x_llmate", "group");
        assertThat(r.getWireBody()).containsEntry("foo", 1);
        assertThat(((java.util.List<?>) r.getWireBody().get("data")).get(0).toString()).contains("AAAAPw==");
        assertThat(r.getUsage().getPromptTokens()).isEqualTo(2);
    }

    @Test
    void rawImageGenerationsReturnUsageAndKeepRequestFields() {
        server.removeContext("/");
        server.createContext("/", ex -> {
            seen.set(ex.getRequestURI() + " " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ("{\"created\":1700000000,\"data\":[{\"b64_json\":\"QUJD\"}],"
                    + "\"usage\":{\"total_tokens\":50,\"input_tokens\":10,\"output_tokens\":40}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        var wire = new java.util.LinkedHashMap<String, Object>();
        wire.put("model", "group");
        wire.put("prompt", "a cat");
        wire.put("background", "transparent");
        wire.put("moderation", "low");
        var req = new com.llmate.model.LlmImageRequest(null, "a cat", "gpt-image-1", 1, null, null, null, java.util.Map.of(), wire);

        var r = adapter().generateImage(req);

        assertThat(seen.get()).startsWith("/v1/images/generations").contains("\"background\":\"transparent\"", "\"model\":\"gpt-image-1\"")
                .doesNotContain("group");
        assertThat(r.getWireBody()).containsKey("usage");
        assertThat(r.getImages()).hasSize(1);
        assertThat(r.getImages().get(0).getB64Json()).isEqualTo("QUJD");
    }
}
