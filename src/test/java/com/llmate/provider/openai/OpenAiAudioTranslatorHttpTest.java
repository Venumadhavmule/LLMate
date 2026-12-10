package com.llmate.provider.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmTranscriptionRequest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

/** The translator against a fake OpenAI server: path, multipart fields, answer formats and error classes. */
class OpenAiAudioTranslatorHttpTest {

    private HttpServer server;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer = "{\"text\":\"hello\",\"language\":\"english\",\"duration\":1.5}";
    private volatile String retryAfter;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            lastPath.set(ex.getRequestURI().getPath());
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            if (retryAfter != null) {
                ex.getResponseHeaders().add("Retry-After", retryAfter);
            }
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

    private OpenAiAudioTranslator translator() {
        return new OpenAiAudioTranslator("http://127.0.0.1:" + server.getAddress().getPort(), "sk-test", null);
    }

    private static LlmTranscriptionRequest req(String fmt) {
        var audio = new ByteArrayResource(new byte[] {9, 8, 7}) {
            @Override public String getFilename() { return "talk.mp3"; }
        };
        return new LlmTranscriptionRequest(null, "whisper-1", audio, "fr", "names", fmt, 0.2f);
    }

    @Test
    void postsMultipartToV1TranslationsAndMapsVerboseJson() {
        answer = "{\"text\":\"hello\",\"language\":\"english\",\"duration\":1.5,"
                + "\"segments\":[{\"id\":0,\"start\":0.0,\"end\":1.5,\"text\":\"hello\"}]}";
        var r = translator().translate(req("verbose_json"));

        assertThat(lastPath.get()).isEqualTo("/v1/audio/translations");
        assertThat(lastAuth.get()).isEqualTo("Bearer sk-test");
        assertThat(lastBody.get()).contains("name=\"file\"; filename=\"talk.mp3\"", "name=\"model\"", "whisper-1",
                "name=\"response_format\"", "verbose_json", "name=\"prompt\"", "names", "name=\"temperature\"");
        assertThat(lastBody.get()).doesNotContain("name=\"language\"");
        assertThat(r.getText()).isEqualTo("hello");
        assertThat(r.getDuration()).isEqualTo(1.5);
        assertThat(r.getSegments()).hasSize(1);
        assertThat(r.getSegments().get(0).getText()).isEqualTo("hello");
    }

    @Test
    void textFormatReturnsTheRawBody() {
        answer = "Hello there";
        var r = translator().translate(req("text"));
        assertThat(r.getText()).isEqualTo("Hello there");
        assertThat(r.getLanguage()).isEqualTo("english");
    }

    @Test
    void rateLimitKeepsRetryAfter() {
        status = 429;
        retryAfter = "7";
        answer = "{\"error\":{\"message\":\"slow down\"}}";
        assertThatThrownBy(() -> translator().translate(req("json")))
                .isInstanceOf(LlmRateLimitException.class)
                .hasMessageContaining("slow down")
                .satisfies(e -> assertThat(((LlmRateLimitException) e).retryAfter())
                        .isEqualTo(java.time.Duration.ofSeconds(7)));
    }
}
